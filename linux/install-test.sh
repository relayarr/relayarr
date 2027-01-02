#!/bin/bash
# Installs Relayarr on this Linux computer as install-linux.sh would, from the package given, pairs a stand-in for a Couchdog
# on the same computer with it, updates it over itself and uninstalls it, checking each. The address the script downloads
# from and the key it checks with are the test's own, as the package isn't signed or published yet. It uses the Docker or
# Podman named, hiding the other, and refuses to run where there's a Relayarr. Everything it installs is in a home folder
# of its own, and removed.
#
#   linux/install-test.sh <docker|podman> <relayarr-linux-….tar.gz> <its version>
set -euo pipefail

with=$1 package=$(cd "$(dirname "$2")" && pwd)/$(basename "$2") version=$3
here=$(cd "$(dirname "$0")" && pwd)
page=http://127.0.0.1:8789
fail() { echo "FAILED: $1" >&2; exit 1; }
has() { [[ $1 == *"$2"* ]]; }
step() { echo "== $1 (${SECONDS} s)"; }
healthy() { curl -fsS --max-time 5 $page/health 2> /dev/null; }

if healthy > /dev/null || [ -n "$($with volume ls -q --filter name=relayarr_relayarr-data)" ]; then echo "There's a Relayarr on this computer already" >&2; exit 2; fi
work=$(mktemp -d)
real_home=$HOME
mkdir "$work/home"
folder="$work/home/relayarr" library="$work/the library" another="$work/another library"
served='' other=''
# Podman keeps its images by HOME: only the installer has the test's own.
cleanup() {
    status=$?
    compose="$with compose"
    [ "$with" != podman ] || ! command -v podman-compose > /dev/null || compose=podman-compose
    if [ -f "$folder/compose.yaml" ]; then
        [ $status = 0 ] || (cd "$folder" && $compose logs relayarr 2>&1 | tail -n 60) || true
        (cd "$folder" && $compose down -v) > /dev/null 2>&1 || true
    fi
    for one in $served $other; do kill "$one" 2> /dev/null || true; done
    $with run --rm -v "$work:/work" --entrypoint sh localhost/relayarr:latest -c 'rm -rf "/work/the library" "/work/another library" /work/one /work/two' > /dev/null 2>&1 || true
    rm -rf "$work"
}
trap cleanup EXIT

# The other engine, and a command to be missing, hidden: a PATH with everything else.
path_without() {
    mkdir -p "$work/$1"
    local dir file name
    for dir in /usr/local/sbin /usr/local/bin /usr/sbin /usr/bin; do
        for file in "$dir"/*; do
            name=${file##*/}
            for hidden in "${@:2}"; do if [ "$name" = "$hidden" ]; then continue 2; fi; done
            [ -e "$work/$1/$name" ] || ln -s "$file" "$work/$1/$name" 2> /dev/null || true
        done
    done
    echo "$work/$1"
}
if [ "$with" = docker ]; then usual=$(path_without usual podman podman-compose); else usual=$(path_without usual docker docker-compose); fi
neither=$(path_without neither docker docker-compose podman podman-compose)

# A release of the test's own, signed with a key of its own.
mkdir -p "$work/site/relayarr/relayarr/releases/latest/download" "$work/made"
openssl genrsa -out "$work/private.pem" 3072 2> /dev/null
openssl rsa -in "$work/private.pem" -pubout -out "$work/key.pem" 2> /dev/null
sign() { openssl dgst -sha256 -sign "$work/private.pem" "$1" | openssl base64 -A; }
# The list as the release writes it, with what comes before and after: $1 its version, $2 its package's signature.
list() {
    printf '{"versionCode":%s,"versionName":"%s","linux":{"path":"/not/this","size":1,"sha256":"no","signature":"no","minRuntime":1},"mac":{"path":"/nor/this","size":1,"sha256":"no","signature":"no"},"linuxInstall":{"path":"/package.tar.gz","size":%s,"sha256":"%s","signature":"%s"}}\n' \
        "${1##*.}" "$1" "$(stat -c %s "$work/site/package.tar.gz")" "$(sha256sum "$work/site/package.tar.gz" | cut -d' ' -f1)" "$2" \
        > "$work/site/relayarr/relayarr/releases/latest/download/relayarr.json"
}
publish() { tar -czf "$work/site/package.tar.gz" -C "$work/made" relayarr; list "$1" "$(sign "$work/site/package.tar.gz")"; }
tar -xzf "$package" -C "$work/made"
# Unpaired, it would update itself to the newest one published, half way through, where this is run at night.
echo 'ENV RELAYARR_RELEASE_CHECK=off' >> "$work/made/relayarr/Dockerfile"
python3 -m http.server 8899 --bind 127.0.0.1 --directory "$work/site" > /dev/null 2>&1 &
served=$!
awk -v key="$work/key.pem" '
    /^-----BEGIN PUBLIC KEY-----$/ { while ((getline line < key) > 0) print line; skipping = 1 }
    !skipping { print }
    /^-----END PUBLIC KEY-----$/ { skipping = 0 }
' "$here/install-linux.sh" | sed -e 's|^\( *site\)=.*|\1=http://127.0.0.1:8899|' -e 's|"=https"|"=http"|' > "$work/install.sh"
grep -q '^ *site=http://127' "$work/install.sh" || fail "the test's copy of install-linux.sh isn't its own"
sed -n '/BEGIN PUBLIC/,/END PUBLIC/p' "$here/install-linux.sh" | cmp - "$here/../launcher/update-key.pem" || fail "install-linux.sh doesn't have launcher/update-key.pem"
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused http://127.0.0.1:8899/ 2> /dev/null || fail "nothing serves the test's release"
# As it's pasted: on sh's input, with a umask of their own and nobody at a terminal.
install() {
    (umask 077 && cd / && env HOME="$work/home" XDG_DATA_HOME="$real_home/.local/share" XDG_CONFIG_HOME="$real_home/.config" \
        DOCKER_CONFIG="$real_home/.docker" PATH="${path:-$usual}" MEDIA_DIR="${media-$library}" setsid sh -s -- "$@" < "$work/install.sh") 2>&1
}
refused() { if said=$(install); then fail "installed: $said"; fi; has "$said" "$1" || fail "it doesn't say \"$1\": $said"; [ ! -e "$folder/.env" ] || fail "it left settings"; }

step "Refused, changing nothing: not signed, no Docker or Podman, a folder that can't be the library"
publish "$version"
list "$version" "$(openssl rand -base64 384 | tr -d '\n')"
refused "The download isn't the one Relayarr published."
publish "$version"
path=$neither refused "Relayarr needs Docker or Podman"
media=Media refused "Give the whole path"
media=$work/home refused "in a folder just for your library"
media=$folder/library refused "is in Relayarr's own folder"
media="$work/a:b" refused "Choose a folder without"
MOVIES_DIR="$work/one" TV_DIR="$work/one" refused "Choose a different folder for TV"
MOVIES_DIR="$work/one/Movies" TV_DIR="$work/one" refused "isn't inside your movies folder, or around it"
MOVIES_DIR="$work/one/Movies, and more" refused "without any of"
MOVIES_DIR="/run/media/$(id -un)/Nowhere/Movies" refused "The drive Nowhere isn't connected."
MOVIES_DIR="$work/one/Movies" TV_DIR="$work/two/TV" DOWNLOADS_DIR="$work/two" refused "Choose a downloads folder that isn't"
[ ! -e "$folder" ] || fail "something was left in $folder"
if head -c 3000 "$work/install.sh" | HOME="$work/home" sh > /dev/null 2>&1 && [ -e "$folder" ]; then fail "a download cut short ran"; fi
has "$(install uninstall || true)" "isn't installed" || fail "uninstalling with none installed doesn't say so"
mkdir -p "$folder"; touch "$folder/theirs"
refused "already something else in"
[ "$(ls -A "$folder")" = theirs ] || fail "it changed a folder of someone's"
rm -r "$folder"
# A copy of the repository there, with someone's work in it.
mkdir -p "$folder/.git" "$folder/linux" "$folder/src"
touch "$folder/linux/setup.sh" "$folder/src/theirs" "$folder/compose.yaml"
find "$folder" | sort > "$work/copy"
refused "a copy of Relayarr's repository in"
find "$folder" | sort | cmp - "$work/copy" || fail "it changed a copy of the repository"
rm -r "$folder"
python3 -m http.server 8791 --bind 127.0.0.1 --directory "$work/home" > /dev/null 2>&1 &
other=$!
curl -fsS -o /dev/null --retry 20 --retry-delay 1 --retry-connrefused http://127.0.0.1:8791/ 2> /dev/null
refused "is using port 8791"
kill "$other"; wait "$other" 2> /dev/null || true; other=''

# Starts an install and stops it ($1: TERM, as Ctrl+C does; KILL, as a power cut does) once its new files are there.
stopped() {
    install > /dev/null &
    local installing=$! setup=''
    for _ in $(seq 300); do [ -f "$folder/.new/LICENSE" ] && [ -f "$folder/.new/.env" ] && break; sleep 0.1; done
    setup=$(pgrep -o -u "$(id -u)" -f '^sh ./relayarr/linux/setup.sh') || fail "it ended before it could be stopped"
    kill "-$1" -- "-$(ps -o pgid= -p "$setup" | tr -d ' ')" || fail "it couldn't be stopped"
    wait "$installing" 2> /dev/null || true
}
in_container() { $with exec "$($with ps -q --filter label=com.docker.compose.project=relayarr)" "$@"; }

step "Stopped part way: nothing is left, or the next run goes on from there"
stopped TERM
[ ! -e "$folder" ] || fail "stopped, it left something: $(ls -A "$folder")"
stopped KILL
sh -c 'sleep 30; : setup.sh' & other=$!
cp "$folder/.new/pid" "$work/pid"; echo $other > "$folder/.new/pid"
has "$(install || true)" "already being installed" || fail "two run at once"
kill "$other"; wait "$other" 2> /dev/null || true; other=''
cp "$work/pid" "$folder/.new/pid"
[ -e "$folder/.new" ] || fail "it was stopped too late for this"

step "Installed"
said=$(install) || fail "it didn't install: $said"
echo "$said"
code=$(sed -n 's/^RELAYARR_SETUP_CODE=//p' "$folder/.env")
has "$said" "http://localhost:8789/welcome?code=$code" && [ -n "$code" ] || fail "it doesn't give the address to set it up"
has "$(healthy)" "\"versionCode\":${version##*.}}" || fail "it isn't version $version: $(healthy)"
[ "$(stat -c %a "$folder/.env")" = 600 ] || fail "its settings aren't theirs alone"
grep -qx "MEDIA_DIR=$library" "$folder/.env" || fail "the library isn't where it was said to be"
curl -fsS "$page/welcome?code=$code" | grep 'name="password"' > /dev/null || fail "the address it gave doesn't open its setup"
! in_container printenv | grep '^[A-Z_]*=[$]{' || fail "a setting reaches it as compose.yaml's text"
grep -qx "RELAYARR_TV_FOLDER=/data/tv" "$folder/.env" && grep -qxF "RELAYARR_PATHS=/data=$library" "$folder/.env" || fail "it doesn't tell Couchdog where the library is"
[ ! -e "$folder/.new" ] || fail "it left something behind"

has "$(install link)" "http://localhost:8789/welcome?code=$code" || fail "it doesn't give the address again"

step "Set up, and a Couchdog on this computer pairs with it, at the addresses Couchdog gives"
curl -fsS $page/setup.json -H 'Content-Type: application/json' -d "{\"code\":\"$code\",\"account\":{\"username\":\"test\",\"password\":\"a long password\"},\"run\":[]}" > /dev/null || fail "it can't be set up"
in_container sh -c 'touch /data/written' || fail "it can't write in the library"
[ "$with" = docker ] || [ "$(stat -c %u "$library/written")" = "$(id -u)" ] || fail "what it writes isn't theirs"
cat > "$work/couchdog.py" <<'PY'
import sys
from http.server import BaseHTTPRequestHandler, HTTPServer
class Couchdog(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        open(sys.argv[1], "ab").write(self.headers["Host"].encode() + b" " + body + b"\n")
        self.send_response(204)
        self.end_headers()
HTTPServer(("0.0.0.0", 8787), Couchdog).serve_forever()
PY
python3 "$work/couchdog.py" "$work/events" 2> /dev/null &
other=$!
pair() {
    local pairing
    pairing=$($with logs "$($with ps -q --filter label=com.docker.compose.project=relayarr)" 2>&1 | sed -n 's/.*Pairing code: \([0-9]*\)-*\([0-9]*\).*/\1\2/p' | tail -n 1)
    [ -n "$pairing" ] || fail "its log has no pairing code"
    curl -sS $page/couchdog/pair -H 'Content-Type: application/json' -d "{\"code\":\"$pairing\",\"couchdog\":{\"instance\":\"test\",\"address\":\"$1\"},\"eventsToken\":\"0123456789abcdef0123456789abcdef0123456789abcdef\",\"sources\":[{\"key\":\"shows\",\"sourceId\":\"shows\"}],\"space\":{\"kind\":\"library\",\"roots\":[\"$library\"]}}"
}
# A Couchdog in a container, then one installed on the computer itself.
for address in host.docker.internal "$(hostname -I | tr ' ' '\n' | grep -m 1 -F .)"; do
    # It knows its sources a moment after it's set up, and checks their folders with Sonarr, which it's still getting.
    for _ in $(seq 120); do
        said=$(pair "http://$address:8787")
        has "$said" '"not_ready"' || has "$said" '"unknown_source"' || break
        sleep 2
    done
    has "$said" '"token"' || fail "a Couchdog on this computer can't pair at $address: $said"
done
in_container curl -fsS --max-time 10 -X POST -d test http://host.docker.internal:8787/ || fail "it can't reach a Couchdog on this computer"

step "Its folder changed, and where Couchdog sees it said, as its words say"
# As they're told to, with what they'd type.
up() {
    (cd "$folder" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose up -d; else $with compose up -d; fi) > "$work/up" 2>&1 || fail "it doesn't start: $(cat "$work/up")"
    for _ in $(seq 60); do ! healthy > /dev/null || return 0; sleep 1; done
    fail "it isn't running"
}
# What a Couchdog that plays from $1 is told.
told() {
    local plays=$library
    library=$1
    for _ in $(seq 120); do
        said=$(pair http://host.docker.internal:8787)
        has "$said" '"not_ready"' || has "$said" '"unknown_source"' || break
        sleep 2
    done
    library=$plays
}
mkdir "$another"
cp -p "$folder/.env" "$work/first.env"
sed -i -e "s|^MEDIA_DIR=.*|MEDIA_DIR=$another|" -e "s|^RELAYARR_PATHS=.*|RELAYARR_PATHS=/data=$another|" "$folder/.env"
up
in_container sh -c '[ ! -e /data/written ]' || fail "its folder didn't change"
told "$library"
echo "$said"
has "$said" '"path_mismatch"' && has "$said" "Add $another/tv under Plays from" || fail "it doesn't ask for its new folder: $said"
has "$said" "both MEDIA_DIR and RELAYARR_PATHS" || fail "it doesn't say where its folder is changed: $said"
told "$another"
has "$said" '"token"' || fail "a Couchdog with its new folder can't pair: $said"
cp -p "$work/first.env" "$folder/.env"
sed -i 's/^RELAYARR_PATHS=.*/RELAYARR_PATHS=/' "$folder/.env"
up
told "$library"
echo "$said"
has "$said" '"unmapped":true' && has "$said" "set RELAYARR_PATHS to" && ! has "$said" "under Plays from" || fail "it doesn't say to tell it where Couchdog sees its folder: $said"
sed -i "s|^RELAYARR_PATHS=.*|RELAYARR_PATHS=/data=$library|" "$folder/.env"
up
told "$library"
has "$said" '"token"' || fail "told where its folder is, a Couchdog can't pair: $said"
cmp "$folder/.env" "$work/first.env" || fail "its settings aren't as they were"
kill "$other"; wait "$other" 2> /dev/null || true; other=''

step "Run again with a newer one: updated, with its settings and account"
echo 'RELAYARR_NAME=Ours' >> "$folder/.env"
# But for the addresses this computer has, which change as networks are made.
settings() { sed "/^RELAYARR_COUCHDOG_ADDRESSES=/d; /^# Written by Relayarr's installer/d" "$folder/.env"; }
settings > "$work/before.env"
echo '# theirs' >> "$folder/compose.yaml"
for file in compose.yaml linux/compose.yaml; do echo '# newer' >> "$work/made/relayarr/$file"; done
newer="0.1.$((${version##*.} + 1))"
sed -i "s/^ENV RELAYARR_INSTALLED_BY=.*/& RELAYARR_TEST=newer/" "$work/made/relayarr/Dockerfile"
publish "$newer"
echo 'services: {relayarr: {volumes: ["/proc/not-there/at-all:/theirs"]}}' > "$folder/compose.override.yaml"
if said=$(install); then fail "it says it runs when it can't start: $said"; fi
has "$said" "Couldn't start Relayarr." || fail "it doesn't say it couldn't start: $said"
tail -n 1 "$folder/compose.yaml.before" | grep -qx '# theirs' || fail "a changed compose.yaml is lost when it can't start"
echo 'services: {relayarr: {labels: {theirs: "yes"}}}' > "$folder/compose.override.yaml"
# As a power cut while its files were put in place leaves it.
rm -rf "$folder/linux" "$folder/app"
said=$(media=/somewhere/else install) || fail "it didn't update: $said"
echo "$said"
has "$said" "$page" || has "$said" "http://localhost:8789" || fail "it doesn't give its address"
! has "$said" "welcome?code=" || fail "it gives a code for an account that's made"
[ "$(in_container printenv RELAYARR_TEST)" = newer ] || fail "the new one doesn't run"
in_container test -e /data/written || fail "it has another library"
[ "$(in_container printenv RELAYARR_NAME)" = Ours ] || fail "its settings don't count"
settings | cmp - "$work/before.env" || fail "its settings changed"
tail -n 1 "$folder/compose.yaml" | grep -qx '# newer' && tail -n 1 "$folder/compose.yaml.before" | grep -qx '# theirs' || fail "a changed compose.yaml isn't kept"
[ "$($with ps -q --filter label=theirs=yes | wc -l)" = 1 ] || fail "compose.override.yaml doesn't count"
[ "$(curl -s -o /dev/null -w '%{redirect_url}' $page/)" = $page/sign-in ] || fail "its account is gone"

step "An update stopped part way, then run again: a changed compose.yaml stays, as the release's hasn't changed"
echo '# theirs again' >> "$folder/compose.yaml"
stopped TERM
healthy > /dev/null && [ ! -e "$folder/.new" ] && settings | cmp - "$work/before.env" || fail "stopped, the one there isn't as it was"
stopped KILL
# As the README has someone do for a Couchdog on another port.
echo 'RELAYARR_COUCHDOG_ADDRESSES=http://host.docker.internal:8797' >> "$folder/.env"
said=$(install) || fail "it didn't go on: $said"
[ "$(in_container printenv RELAYARR_COUCHDOG_ADDRESSES)" = http://host.docker.internal:8797 ] || fail "the address they gave doesn't count"
tail -n 1 "$folder/compose.yaml" | grep -qx '# theirs again' || fail "a changed compose.yaml didn't stay"

step "An update whose image can't be built leaves the one there running"
echo 'RUN exit 1' >> "$work/made/relayarr/Dockerfile"
publish "$newer"
if said=$(install); then fail "installed one that can't be built"; fi
has "$said" "Couldn't update Relayarr. The one you have is as it was." || fail "it doesn't say it couldn't: $said"
healthy > /dev/null && ! grep -q 'RUN exit 1' "$folder/Dockerfile" && [ ! -e "$folder/.new" ] || fail "the one there isn't as it was"

step "Uninstalled, keeping its data"
said=$(install uninstall) || fail "it didn't uninstall: $said"
echo "$said"
if healthy > /dev/null; then fail "it's still running"; fi
[ -f "$folder/.env" ] && [ -n "$($with volume ls -q --filter name=relayarr_relayarr-data)" ] && [ -f "$library/written" ] || fail "its data is gone"

step "Beside one from a copy of the repository: left as it is"
mkdir "$work/clone"
cp -R "$folder/." "$work/clone/"
rm -rf "$folder"
(cd "$work/clone" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose up -d; else $with compose up -d; fi) > /dev/null 2>&1
said=$(install) || fail "it fails beside one that's there: $said"
has "$said" "already installed on this computer, in $work/clone" && [ ! -e "$folder" ] || fail "it doesn't leave that one alone: $said"
mv "$work/clone" "$folder"

step "Installed anew, with movies and shows apart"
(cd "$folder" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose down -v; else $with compose down -v; fi) > /dev/null 2>&1
rm -rf "$folder"
sed -i '/^RUN exit 1$/d' "$work/made/relayarr/Dockerfile"
publish "$newer"
mkdir -p "$work/one/Movies" "$work/two"
touch "$work/one/Movies/theirs"
said=$(media='' MOVIES_DIR="$work/one/Movies" TV_DIR="$work/two/TV" install) || fail "it didn't install: $said"
echo "$said"
has "$said" "Movies: $work/one/Movies" && has "$said" "TV: $work/two/TV" && has "$said" "Downloads: $work/one/Relayarr downloads" || fail "it doesn't say where they go"
in_container sh -c 'touch /data/Movies/a /tv/TV/b "/data/Relayarr downloads/c" "/tv/Relayarr deleted files/d"' || fail "it can't write in each of them"
[ -e "$work/one/Movies/a" ] && [ -e "$work/two/TV/b" ] && [ -e "$work/one/Relayarr downloads/c" ] && [ -e "$work/one/Movies/theirs" ] || fail "they aren't where they were said to be"
grep -qxF "RELAYARR_PATHS=/data=$work/one,/tv=$work/two" "$folder/.env" || fail "it doesn't tell Couchdog where they are: $(grep PATHS "$folder/.env")"

step "Installed on a drive this computer adds as it's connected"
(cd "$folder" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose down -v; else $with compose down -v; fi) > /dev/null 2>&1
rm -rf "$folder"
# As a desktop adds one: udisks, asked by whoever's signed in.
command -v udisksctl > /dev/null || sudo apt-get install -yq udisks2 > /dev/null
echo 'polkit.addRule(function(action) { if (action.id.indexOf("org.freedesktop.udisks2.") == 0) return polkit.Result.YES; });' | sudo tee /etc/polkit-1/rules.d/00-relayarr-test.rules > /dev/null
sudo systemctl restart polkit udisks2
truncate -s 200M "$work/drive.img"
mkfs.ext4 -q -L Films -E "root_owner=$(id -u):$(id -g)" "$work/drive.img"
loop=$(sudo losetup --find --show "$work/drive.img")
connect() { udisksctl mount -b "$loop" | sed -n 's/^Mounted .* at \(.*[^.]\)\.\{0,1\}$/\1/p'; }
# Once udisks has seen what's on it.
for _ in 1 2 3 4 5 6 7 8 9 10; do
    drive=$(connect 2> /dev/null) && [ -n "$drive" ] && break
    sleep 1
done
[ -n "$drive" ] || fail "udisks doesn't add the drive"
echo "it's added at $drive"
said=$(media='' MOVIES_DIR="$drive/Movies" TV_DIR="$work/two/TV" install) || fail "it didn't install: $said"
owner=$(stat -c %u:%g "${drive%/*}")
has "$said" "Movies: $drive/Movies" || fail "it doesn't say where they go: $said"
grep -qxF "MEDIA_DIR=${drive%/*}" "$folder/.env" && grep -qxF MEDIA_MOUNT=rslave "$folder/.env" || fail "the container has the drive itself: $(grep MEDIA "$folder/.env")"
missing() { in_container sh -c "! [ -e '/data/Films' ]"; }
in_container sh -c 'setpriv --reuid="$PUID" --regid="$PGID" --clear-groups touch /data/Films/Movies/a "/data/Films/Relayarr deleted files/b"' || fail "it can't write on the drive"
# Taken out while it's used, and the container started without it.
sudo umount -l "$drive"
sudo rmdir "$drive" 2> /dev/null || true
missing || fail "the container still has it"
$with restart "$($with ps -q --filter label=com.docker.compose.project=relayarr)" > /dev/null
missing && [ ! -e "$drive" ] || fail "something was made in the drive's place"
[ "$(stat -c %u:%g "${drive%/*}")" = "$owner" ] || fail "the folder drives are added in was $owner's, and is $(stat -c %u:%g "${drive%/*}")'s"
again=$(connect)
[ "$again" = "$drive" ] || fail "it came back as $again, not $drive"
in_container [ -e /data/Films/Movies/a ] || fail "the container doesn't see it's back"
sudo umount "$drive"

step "Installed on one in /etc/fstab: given as it is"
(cd "$folder" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose down -v; else $with compose down -v; fi) > /dev/null 2>&1
rm -rf "$folder"
drive="/media/relayarr-test/the library"
sudo mkdir -p "$drive"
sudo cp /etc/fstab "$work/fstab"
echo "$loop /media/relayarr-test/the\\040library ext4 noauto 0 0" | sudo tee -a /etc/fstab > /dev/null
sudo mount "$drive"
said=$(media='' MOVIES_DIR="$drive/Media/Movies" TV_DIR="$work/two/TV" install) || fail "it didn't install: $said"
sudo cp "$work/fstab" /etc/fstab
grep -qxF "MEDIA_DIR=$drive/Media" "$folder/.env" && ! grep -q "^[A-Z]*_MOUNT=rslave\|^RELAYARR_STARTS_AGAIN=false" "$folder/.env" || fail "it's taken for one a desktop added: $(grep "MEDIA\|STARTS" "$folder/.env")"
! has "$said" "adds when it's connected" || fail "it's said to be one: $said"
(cd "$folder" && if [ "$with" = podman ] && command -v podman-compose > /dev/null; then podman-compose down -v; else $with compose down -v; fi) > /dev/null 2>&1
sudo umount "$drive"
sudo rm -d "$drive" /media/relayarr-test
sudo losetup -d "$loop"
step "All passed"
