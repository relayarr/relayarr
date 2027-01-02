#!/bin/bash
# Installs Relayarr on this Mac as install-mac.sh would, from the package given, sets it up with the apps it installs
# itself, updates it over itself and by itself, and uninstalls it, checking each. Everything it installs is in a home folder
# of its own, whose name has what a path may (a space, an &). But launchd starts it, and so the apps, with the real home folder
# of whoever runs this, as it does for everyone: that's where the apps would look for a Sonarr, Radarr, Prowlarr or SABnzbd of
# theirs. So the test puts made-up settings there, and checks that nothing reads, changes or deletes them. It refuses to run
# where there are real ones, and where Relayarr is running (launchd's service has Relayarr's own name). The test's own home is
# in the real one's Library, as Relayarr's data is for everyone: among what the apps are refused. The address the script downloads from and the key it checks with are the test's own, as the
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

account=$(dscl . -read "/Users/$(id -un)" NFSHomeDirectory | sed -n 's/^NFSHomeDirectory: //p')
[ -d "$account" ] || fail "this account has no home folder"
account=$(cd "$account" && pwd -P)
# Where the apps keep their settings, in the real home folder: a real one there is never put at risk.
theirs=()
for app in Sonarr Radarr Prowlarr SABnzbd; do theirs+=("$account/.config/$app" "$account/Library/Application Support/$app"); done
for folder in "${theirs[@]}" "$account/.sabnzbd" "$account/.local/share/"{Sonarr,Radarr,Prowlarr}; do
    if [ -e "$folder" ] || [ -L "$folder" ]; then echo "This account has real settings in $folder. Run this test on a Mac, or an account, without them." >&2; exit 2; fi
done

# Its whole path, as processes and launchd say it.
mkdir -p "$account/Library/Application Support"
work=$(cd "$(mktemp -d "$account/Library/Application Support/relayarr-install-test.XXXXXX")" && pwd -P)
export HOME="$work/a home & <more>"
mkdir "$HOME"
data="$HOME/Library/Application Support/Relayarr"
program="$data/program"
plist="$HOME/Library/LaunchAgents/$label.plist"
library="$work/the library"
export RELAYARR_MEDIA="$library"
# Relayarr's own process, never the launcher's, whose command line ends with Relayarr's.
relayarr_pid() { pgrep -f "^$program/Relayarr.app/Contents/runtime/Contents/Home/bin/java .*jar relayarr.jar\$"; }

served='' other='' apps='' made=() made_config=''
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
    for one in $served $other $apps; do kill "$one" 2> /dev/null || true; done
    [ -z "${drive:-}" ] || hdiutil detach -quiet -force "$drive" || true
    [ ! -x "$program/uninstall.sh" ] || "$program/uninstall.sh" --data || true
    # The made-up ones, made below and only while there were none.
    for folder in ${made[@]+"${made[@]}"}; do rm -rf "$folder"; done
    [ -z "$made_config" ] || rmdir "$account/.config" 2> /dev/null || true
    chmod -R u+w "$work"
    rm -rf "$work"
}
trap cleanup EXIT

# Made-up settings where each app looks for its own, on a port nothing uses.
[ -d "$account/.config" ] || made_config=1
for folder in "${theirs[@]}"; do
    made+=("$folder")
    mkdir -p "$folder/Backups"
    printf '<Config>\n  <Port>18989</Port>\n  <ApiKey>11111111111111111111111111111111</ApiKey>\n</Config>\n' > "$folder/config.xml"
    echo 'made up by mac/install-test.sh' > "$folder/made-up.txt"
    echo 'made up by mac/install-test.sh' > "$folder/Backups/made-up.txt"
done
# Each folder and file there: its name, its times of change, its permissions, its size and what's in it.
state_of_theirs() {
    find "${theirs[@]}" -exec stat -f '%N %i %m %c %Sp %z' {} + 2>&1 | sort
    find "${theirs[@]}" -type f -exec shasum -a 256 {} + 2>&1 | sort
}
before_any=$(state_of_theirs)
theirs_untouched() {
    [ "$(state_of_theirs)" = "$before_any" ] || fail "the settings of their own apps were changed: $(diff <(echo "$before_any") <(state_of_theirs) || true)"
    [ ! -d "$data" ] || [ -z "$(find "$data" -name 'made-up*')" ] || fail "the settings of their own apps were copied: $(find "$data" -name 'made-up*')"
}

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
refused "$HOME/." "Choose a folder just for your library"
refused "$HOME/Media/.." "Give the whole path"
refused "$HOME/library" "Choose a folder just for your library"
refused "$HOME/.config" "Choose a folder just for your library"
refused "$HOME/Library/Application Support" "Choose a folder just for your library"
ln -s "$HOME/Library" "$work/link to Library"
refused "$work/link to Library" "Choose a folder just for your library"
refused "$account" "Choose a folder just for your library"
refused /Users "Choose a folder just for your library"
refused /System/Media "Can't write in /System."
# One they can write in, in one they can't.
mkdir -p "$work/theirs/Movies"
chmod 555 "$work/theirs"
if said=$(RELAYARR_MEDIA='' RELAYARR_MOVIES_FOLDER="$work/theirs/Movies" as_whoever 2>&1); then fail "installed with nowhere for deleted films"; fi
has "$said" "can't write in $work/theirs." || has "$said" "can't write in $(cd "$work/theirs" && pwd -P)." || fail "it doesn't say what can't be written in: $said"
chmod 755 "$work/theirs"
# In Relayarr's own data folder, however it's given.
ln -s "$data" "$work/link"
ln -s "$data/Media" "$work/link to nothing"
for folder in "$data" "$data/Media/Films" "$work/link/Media" "$data/../relayarr/Media" "$HOME/LIBRARY/application support/RELAYARR/Media"; do
    refused "$folder" "is in Relayarr's own folder"
done
refused "$work/link to nothing" "isn't a folder"
# A drive macOS only reads, as one formatted for Windows is.
mkdir "$work/drive"
hdiutil create -quiet -size 8m -fs HFS+ -volname "Relayarr Test Drive" -srcfolder "$work/drive" -format UDRO "$work/drive.dmg"
drive=$(hdiutil attach -nobrowse -readonly "$work/drive.dmg" | sed -n 's:.*\(/Volumes/.*\)$:\1:p')
[ -d "$drive" ] || fail "the test's drive isn't there"
refused "$drive/Media" "This Mac can read that drive but not write to it."
ln -s "$drive" "$work/whole drive"
refused "$work/whole drive" "not the whole drive"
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
# Couchdog's.
python3 -m http.server 8790 --bind 127.0.0.1 --directory "$work/port" > /dev/null 2>&1 &
other=$!
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused http://127.0.0.1:8790/ 2> /dev/null || fail "nothing has port 8790"
if said=$(as_whoever 2>&1); then fail "installed with Couchdog's port taken"; fi
has "$said" "is using port 8790" || fail "it doesn't say Couchdog's port is taken: $said"
kill "$other"
wait "$other" 2> /dev/null || true
other=''
[ ! -e "$program" ] && [ ! -e "$program.new" ] && [ ! -e "$plist" ] && [ ! -e "$data/relayarr.env" ] || fail "an install that was refused left something"

step "Installed, over what one stopped half way left, beside a Prowlarr of their own, with a port of its apps' pages taken"
# Until it's installed again over itself.
python3 -m http.server 8797 --bind 127.0.0.1 --directory "$work/port" > /dev/null 2>&1 &
apps=$!
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused http://127.0.0.1:8797/ 2> /dev/null || fail "nothing has port 8797"
# Its apps' pages over HTTPS, on others: past 8799, which the test's own release is served on.
moved() {
    local port
    for port in 8790 8791 8794 8800 8803; do lsof -nP -a -p "$(relayarr_pid)" -iTCP:$port -sTCP:LISTEN > /dev/null || return 1; done
    ! lsof -nP -a -p "$(relayarr_pid)" -iTCP:8795-8798 -sTCP:LISTEN > /dev/null
}
# Its settings, and an older version's, which has the same port and a key it no longer takes.
mkdir -p "$program.new/app" "$HOME/.config/Prowlarr" "$HOME/Library/Application Support/Prowlarr"
prowlarr_config() { printf '<Config>\n  <Port>19696</Port>\n  <UrlBase>/prowl</UrlBase>\n  <ApiKey>%s</ApiKey>\n</Config>\n' "$1"; }
prowlarr_config fedcba9876543210 > "$HOME/Library/Application Support/Prowlarr/config.xml"
prowlarr_config 0123456789abcdef > "$HOME/.config/Prowlarr/config.xml"
cat > "$work/prowlarr.py" <<'PY'
from http.server import BaseHTTPRequestHandler, HTTPServer
class Prowlarr(BaseHTTPRequestHandler):
    def do_GET(self):
        good = self.path == "/prowl/" or self.path == "/prowl/api/v1/system/status" and self.headers["X-Api-Key"] == "0123456789abcdef"
        self.send_response(200 if good else 401)
        self.end_headers()
        self.wfile.write(b"<title>Prowlarr</title>")
HTTPServer(("127.0.0.1", 19696), Prowlarr).serve_forever()
PY
python3 "$work/prowlarr.py" > /dev/null 2>&1 &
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
moved || fail "its apps' pages aren't on other ports: $(lsof -nP -a -p "$pid" -iTCP -sTCP:LISTEN)"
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

# Another Relayarr on the port, as one in Docker would be.
cat > "$work/another.py" <<'PY'
from http.server import BaseHTTPRequestHandler, HTTPServer
class Another(BaseHTTPRequestHandler):
    def log_message(self, *_): pass
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b'{"app":"relayarr","versionCode":1}')
HTTPServer(("127.0.0.1", 8789), Another).serve_forever()
PY
step "One that starts and never answers puts the one there back, running, whoever else answers on its port"
cp "$work/made/relayarr/$label.plist" "$work/broken/relayarr/"
echo 'not Relayarr' > "$work/broken/relayarr/app/relayarr.jar"
# Given up on sooner than it is for everyone.
sed -i '' 's/^wait=300$/wait=25/' "$work/broken/relayarr/install.sh"
grep -q '^wait=25$' "$work/broken/relayarr/install.sh" || fail "the test's installer waits as long as everyone's"
pack "$work/broken"
list "$(sign "$work/site/package.tar.gz")"
as_whoever > "$work/never.log" 2>&1 &
other=$!
swapped() { [ -e "$program.old" ] && grep -q 'not Relayarr' "$program/app/relayarr.jar"; }
until_so 60 swapped || fail "the one there isn't kept while the new one starts: $(cat "$work/never.log")"
python3 "$work/another.py" &
another=$!
until_so 10 healthy > /dev/null || fail "nothing stands in for another Relayarr"
going_back() { grep -q 'Going back' "$work/never.log"; }
until_so 60 going_back || fail "another Relayarr on the port is taken for the new one: $(cat "$work/never.log")"
kill "$another"
wait "$another" 2> /dev/null || true
if wait "$other"; then fail "installed one that never answers"; fi
other=''
said=$(cat "$work/never.log")
has "$said" "The version you had is back and running." || fail "it doesn't say the one there is back: $said"
healthy > /dev/null && relayarr_pid > /dev/null || fail "the one there isn't running after one that never answered"
cmp -s "$program/app/relayarr.jar" "$work/made/relayarr/app/relayarr.jar" || fail "the one there isn't back"
for left in "$program.old" "$program.new" "$program.done" "$program/$label.plist"; do [ ! -e "$left" ] || fail "one that never answered left $left"; done

step "One that takes connections and never answers is given up on by the clock"
as_whoever > "$work/never.log" 2>&1 &
other=$!
until_so 60 swapped || fail "the new one isn't put in: $(cat "$work/never.log")"
began=$SECONDS
python3 -c 'import socket, time
taken = socket.socket()
taken.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
taken.bind(("127.0.0.1", 8789))
taken.listen(200)
time.sleep(300)' &
silent=$!
until_so 120 going_back || fail "it's never given up on: $(cat "$work/never.log")"
took=$((SECONDS - began))
kill "$silent"
wait "$silent" 2> /dev/null || true
[ $took -lt 45 ] || fail "25 seconds of waiting took $took"
if wait "$other"; then fail "installed one that never answers"; fi
other=''
has "$(cat "$work/never.log")" "The version you had is back and running." || fail "it doesn't say the one there is back: $(cat "$work/never.log")"

# Ctrl-C, again while it's putting the one there back, then the window closed. $1: what the installer says before the first.
interrupted() {
    /usr/bin/expect > "$work/expect.log" 2>&1 <<EXPECT || { cat "$work/expect.log"; fail "it can't be stopped after \"$1\""; }
set timeout 60
spawn sh -c "cat '$work/install.sh' | sh"
expect "$1" {} timeout { exit 1 }
sleep $2
send "\003"
sleep 0.3
send "\003"
sleep 0.5
send "\003"
sleep 0.2
close
EXPECT
    back() { [ ! -e "$program.old" ] && [ ! -e "$program.new" ] && cmp -s "$program/app/relayarr.jar" "$work/made/relayarr/app/relayarr.jar" && healthy > /dev/null; }
    until_so 90 back || fail "the one there isn't back and running after Ctrl-C and the window closed, after \"$1\": $(ls "$data")"
    [ ! -e "$program/$label.plist" ] && launchctl print "$service" > /dev/null || fail "its launch agent isn't back"
}
step "Stopped while the new one starts, and again while the one there is put back"
interrupted "Starting Relayarr" 3
step "Stopped as it goes back by itself"
interrupted "Going back to the one you had." 0

step "One whose install was cut short, and that never worked, goes: the one before is back"
rm "$work/broken/relayarr/uninstall.sh"
pack "$work/broken"
list "$(sign "$work/site/package.tar.gz")"
cp -R "$program" "$program.old"
cp "$plist" "$program.old/"
echo 'not Relayarr' > "$program/app/relayarr.jar"
launchctl kickstart -k "$service"
unhealthy() { ! healthy > /dev/null; }
until_so 30 unhealthy || fail "the broken one answers"
if as_whoever > /dev/null 2>&1; then fail "installed a package with a file missing"; fi
until_so 60 healthy > /dev/null || fail "the one known to work isn't running"
[ ! -e "$program.old" ] && cmp -s "$program/app/relayarr.jar" "$work/made/relayarr/app/relayarr.jar" || fail "the one known to work isn't back"

step "One whose install was cut short, while another Relayarr answers on its port: both versions stay"
cp -R "$program" "$program.old"
cp "$plist" "$program.old/"
echo 'an older Relayarr' > "$program.old/app/relayarr.jar"
launchctl bootout "$service"
unloaded() { ! launchctl print "$service" > /dev/null 2>&1; }
until_so 60 unloaded || fail "Relayarr doesn't stop"
python3 "$work/another.py" &
another=$!
until_so 10 healthy > /dev/null || fail "nothing stands in for another Relayarr"
if said=$(as_whoever 2>&1); then fail "installed beside another Relayarr on its port"; fi
kill "$another"
wait "$another" 2> /dev/null || true
has "$said" "Another Relayarr is already running on this Mac." || fail "it doesn't say another is running: $said"
has "$(cat "$program.old/app/relayarr.jar" 2>&1)" 'an older Relayarr' && cmp -s "$program/app/relayarr.jar" "$work/made/relayarr/app/relayarr.jar" || fail "one of the two versions is gone: $(ls "$data")"
launchctl print "$service" > /dev/null || fail "its launch agent isn't back"

step "One whose install was cut short, and that has worked since, stays: the one before goes"
if as_whoever > /dev/null 2>&1; then fail "installed a package with a file missing"; fi
[ ! -e "$program.old" ] && [ ! -e "$program.done" ] && cmp -s "$program/app/relayarr.jar" "$work/made/relayarr/app/relayarr.jar" || fail "the one that works was swapped for the one before"
until_so 60 healthy > /dev/null || fail "the one that works isn't running"
rm -rf "$work/broken"

step "Installed again over itself, keeping its settings"
pack "$work/made"
list "$(sign "$work/site/package.tar.gz")"
# A test's Relayarr never announces itself, and looks for its own new releases at the test's own address.
printf 'RELAYARR_MDNS=false\nRELAYARR_PORT = "8789" \nLAUNCHER_RELEASES=http://127.0.0.1:8799/next/relayarr.json\n' >> "$data/relayarr.env"
said=$(RELAYARR_MEDIA="$work/another" as_whoever 2>&1) || fail "it didn't install again: $said"
has "$(cat "$data/relayarr.env")" "RELAYARR_MEDIA=$library" && has "$said" "  $library" || fail "installing again changed its library folder"
[ "$(cat "$data/setup-code")" = "$code" ] || fail "installing again changed its setup code"
moved || fail "installed again, its apps' pages aren't on other ports: $(lsof -nP -a -p "$(relayarr_pid)" -iTCP -sTCP:LISTEN)"
kill "$apps"
wait "$apps" 2> /dev/null || true
apps=''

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

step "Their own apps' settings are as they were, and out of its apps' reach"
theirs_untouched
# As any version of an app would be, whatever it tried there: what Relayarr runs each with, around other programs.
for app in sonarr radarr prowlarr sabnzbd; do
    has "$(ps -Eww -o command= -p "$(pgrep -f "^$data/apps/$app-" | head -n 1)")" " HOME=$data/$app/home" || fail "$app has the real home folder"
    as_app() { /usr/bin/sandbox-exec -f "$data/$app/relayarr.sb" "$@"; }
    as_app /usr/bin/true || fail "nothing runs as $app does"
    for folder in "${theirs[@]}"; do
        if as_app /bin/cat "$folder/made-up.txt" > /dev/null 2>&1; then fail "$app can read $folder"; fi
        if as_app /bin/ls "$folder" > /dev/null 2>&1; then fail "$app can list $folder"; fi
        if as_app /bin/cp -R "$folder" "$data/$app/taken" 2> /dev/null; then fail "$app can copy $folder"; fi
        if as_app /bin/mv "$folder" "$data/$app/taken" 2> /dev/null; then fail "$app can move $folder"; fi
        if as_app /bin/rm -rf "$folder" 2> /dev/null && [ ! -e "$folder" ]; then fail "$app can delete $folder"; fi
        if as_app /usr/bin/touch "$folder/new" 2> /dev/null; then fail "$app can write in $folder"; fi
    done
    for folder in "$account/.config" "$account/Library/Application Support"; do
        if as_app /bin/mv "$folder" "$folder.moved" 2> /dev/null; then mv "$folder.moved" "$folder"; fail "$app can move $folder"; fi
    done
    rm -rf "$data/$app/taken"
    as_app /usr/bin/touch "$data/$app/new" "$library/tv/new" || fail "$app can't write in its data or the library"
    rm "$data/$app/new" "$library/tv/new"
done
theirs_untouched

step "Its library gone, and back"
mv "$library" "$work/away"
echo 'in the way' > "$library"
gone() { home=$(curl -fsS -b "$work/cookies" "$page/") && has "$home" "find your movies folder, $library"; }
back() { home=$(curl -fsS -b "$work/cookies" "$page/") && ! has "$home" "find your movies folder"; }
until_so 60 gone || fail "it doesn't say its movies folder is missing: $(grep -o "Can[^<]*folder[^<]*" <<< "$home" || true)"
# What downloads waits with it, so it saves nothing in its place.
waiting() { now=$(curl -fsS -b "$work/cookies" "$page/apps/status") && has "$now" '"state":"waiting"'; }
until_so 60 waiting || fail "SABnzbd doesn't wait for its folder: $now"
rm "$library"
mv "$work/away" "$library"
until_so 60 back || fail "it still says its movies folder is missing"
until_so 120 all_running || fail "SABnzbd doesn't start once its folder is back: $now"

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

step "An app's data waits for the installer, which may go back from a version just installed"
# As just after it's put in, by one that came with an older Radarr.
ran=$(cat "$data/radarr/relayarr-version")
echo 1.0 > "$data/radarr/relayarr-version"
mkdir "$program.old"
launchctl kickstart -k "$service"
waits() { has "$(tail -n 200 "$data/logs/service.log")" "Radarr $ran waits until this Relayarr has started well"; }
until_so 90 waits || fail "Radarr doesn't wait"
others() { arr sonarr 8989 v3 system/status > /dev/null && arr prowlarr 9696 v1 system/status > /dev/null; }
until_so 90 others || fail "the apps that needn't wait do"
if pgrep -f "^$data/apps/radarr-" > /dev/null || [ "$(cat "$data/radarr/relayarr-version")" != 1.0 ]; then fail "Radarr moved its data on before the installer was done"; fi
rmdir "$program.old"
until_so 90 all_running || fail "Radarr doesn't start once the installer is done: $now"
[ "$(cat "$data/radarr/relayarr-version")" = "$ran" ] || fail "Radarr's version isn't kept"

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

step "Its data isn't deleted while the library is in it"
cp "$data/relayarr.env" "$work/relayarr.env"
mkdir -p "$data/Films/movies"
for folder in "$data/Films" "$work/link/films"; do
    printf 'RELAYARR_MEDIA = "%s"\n' "$folder" >> "$data/relayarr.env"
    if said=$(sh "$work/install.sh" uninstall --data 2>&1); then fail "deleted its data with the library in it"; fi
    has "$said" "Your library folder, $folder, is in it." || fail "it doesn't say the library is in its data: $said"
    [ -d "$data/Films/movies" ] && healthy > /dev/null || fail "it changed something before refusing"
    if said=$(as_whoever 2>&1); then fail "installed again with the library in its data"; fi
    has "$said" "is in Relayarr's own folder" || fail "it doesn't say where the library is: $said"
done
rm -r "$data/Films"
# One that isn't a whole path, which someone may write there by hand. Each must answer, not go round for ever.
soon() { /usr/bin/perl -e 'alarm 60; exec @ARGV' "$@"; }
for folder in '~/Media' Media '$HOME/Media'; do
    echo "RELAYARR_MEDIA=$folder" >> "$data/relayarr.env"
    if said=$(soon sh "$program/uninstall.sh" --data 2>&1); then fail "deleted its data with its library in $folder"; fi
    has "$said" "is $folder, which isn't a whole path" || fail "uninstalling doesn't say what's wrong with $folder: $said"
    if said=$(soon sh "$work/install.sh" 2>&1); then fail "installed again with its library in $folder"; fi
    has "$said" "is $folder, which isn't a whole path" && has "$said" "such as RELAYARR_MEDIA=$HOME/Media," || fail "it doesn't say what to write for $folder: $said"
    healthy > /dev/null && [ -x "$program/uninstall.sh" ] || fail "it changed something before refusing $folder"
done
echo "RELAYARR_MEDIA=$HOME/Library" >> "$data/relayarr.env"
if said=$(soon sh "$work/install.sh" 2>&1); then fail "installed again with its library in Library"; fi
has "$said" "has other programs' settings in it" || fail "it doesn't say what's wrong with Library: $said"
cp "$work/relayarr.env" "$data/relayarr.env"
# Nor while any of the three is, for one whose movies and shows are apart.
for name in RELAYARR_MOVIES_FOLDER RELAYARR_TV_FOLDER RELAYARR_DOWNLOADS_FOLDER; do
    mkdir -p "$data/Apart"
    echo "$name=$data/Apart" >> "$data/relayarr.env"
    if said=$(sh "$work/install.sh" uninstall --data 2>&1); then fail "deleted its data with $name in it"; fi
    has "$said" "folder, $data/Apart, is in it." && [ -d "$data/Apart" ] && healthy > /dev/null || fail "it changed something before refusing $name: $said"
    rmdir "$data/Apart"
    cp "$work/relayarr.env" "$data/relayarr.env"
done

step "Uninstalled, keeping what it keeps"
# Not with the library in what it deletes.
mkdir "$data/apps/Films"
echo "RELAYARR_MEDIA=$data/apps/Films" >> "$data/relayarr.env"
if said=$(sh "$work/install.sh" uninstall 2>&1); then fail "uninstalled with the library in what it deletes"; fi
has "$said" "is in its program" && [ -d "$data/apps/Films" ] && healthy > /dev/null || fail "it changed something before refusing: $said"
rmdir "$data/apps/Films"
# Else it can be uninstalled whatever the library folder is, and says how to delete its data only when that's safe.
echo 'RELAYARR_MEDIA=~/Media' >> "$data/relayarr.env"
said=$(soon sh "$work/install.sh" uninstall 2>&1) || fail "it can't be uninstalled: $said"
has "$said" "Your movies and shows weren't touched." && has "$said" "Its settings and history are still in $data." || fail "it doesn't say what stays: $said"
has "$said" "Relayarr is uninstalled." && ! has "$said" "rm -rf" || fail "uninstalling says to delete data its library may be in: $said"
! has "$(sh "$work/install.sh" uninstall 2>&1 || true)" "rm -rf" || fail "uninstalling again says to delete data its library may be in"
cp "$work/relayarr.env" "$data/relayarr.env"
if launchctl print "$service" > /dev/null 2>&1 || pgrep -f "$data" > /dev/null; then fail "it's still running: $(pgrep -lf "$data")"; fi
for path in "$program" "$plist" "$data/launcher" "$data"/apps/sonarr-*; do [ ! -e "$path" ] || fail "$path is still there"; done
for path in relayarr.env settings.json apps/keys.json sonarr/sonarr.db; do [ -f "$data/$path" ] || fail "uninstalling lost its $path"; done
has "$(sh "$work/install.sh" uninstall --data 2>&1 || true)" "rm -rf '$data'" || fail "uninstalling again doesn't say how to delete its data"

step "Installed over what it kept, then all of it deleted"
# At one address of this Mac's alone, where it has one.
address=$(ipconfig getifaddr "$(route -n get default 2> /dev/null | awk '/interface:/ {print $2}')" 2> /dev/null || true)
[ -z "$address" ] || { echo "RELAYARR_HOST=$address" >> "$data/relayarr.env"; page=http://$address:8789; }
said=$(as_whoever 2>&1) || fail "it didn't install over its data: $said"
has "$said" "  ${page/127.0.0.1/localhost}" || fail "it doesn't give its address, $page: $said"
! has "$said" "welcome?code=" || fail "it asks to be set up again"
[ "$(sign_in 'second password')" = 302 ] || fail "installing over its data lost its account"
# As a power cut leaves it, between the program going and the new one coming.
mv "$program" "$program.old"
sh "$work/install.sh" uninstall --data
[ ! -e "$data" ] && [ ! -e "$plist" ] || fail "its data is still there"
[ -d "$library/movies" ] || fail "uninstalling touched the library"

theirs_untouched

step "Installed in Terminal, which asks for the folders"
# A folder dragged from Finder comes with a backslash before each space, and a space after it.
dragged=$(sed 's/ /\\ /g' <<< "$library")
/usr/bin/expect > "$work/expect.log" 2>&1 <<EXPECT || { cat "$work/expect.log"; fail "it doesn't install in Terminal"; }
set timeout 120
spawn env -u RELAYARR_MEDIA sh -c "cat '$work/install.sh' | sh"
expect "Folder: " { send "/Volumes\r" } timeout { exit 1 }
expect "Choose a folder just for your library" {} timeout { exit 1 }
expect "Folder: " { send -- {$dragged }; send "\r" } timeout { exit 1 }
expect "TV shows" {} timeout { exit 1 }
expect "Folder: " { send -- {$dragged/movies}; send "\r" } timeout { exit 1 }
expect "isn't inside your movies folder" {} timeout { exit 1 }
expect "Folder: " { send "\r" } timeout { exit 1 }
expect "downloads go" {} timeout { exit 1 }
expect "Folder: " { send "\r" } timeout { exit 1 }
expect "Press Return to set up Relayarr in your browser." {} timeout { exit 1 }
close
EXPECT
for line in "RELAYARR_MOVIES_FOLDER=$library" "RELAYARR_TV_FOLDER=${library%/*}/TV" "RELAYARR_DOWNLOADS_FOLDER=${library%/*}/Relayarr downloads"; do
    has "$(cat "$data/relayarr.env")" "$line" || fail "the folders chosen aren't its own: $(cat "$data/relayarr.env")"
done
sh "$work/install.sh" uninstall --data
theirs_untouched
echo "PASSED (${SECONDS} s)"
