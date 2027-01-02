#!/bin/sh
# Uninstalls Relayarr from this Mac, as whoever installed it: the program, the apps' programs it downloaded, and its launch
# agent. People run it as `install-mac.sh uninstall`. What Relayarr and its apps keep (settings, history, keys) stays for a
# later install, unless --data says to delete it too. Movies, shows and downloads are never touched: with any of their folders in
# the data folder, --data is refused.
set -eu
# macOS's own programs, never another by the same name first on the PATH of whoever runs this.
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH

label=io.github.relayarr.relayarr
service=gui/$(id -u)/$label
data="$HOME/Library/Application Support/Relayarr"
settings="$data/relayarr.env"

fail() { echo "$1" >&2; exit 1; }
loaded() { launchctl print "$service" > /dev/null 2>&1; }
# These five are install.sh's.
# A setting in relayarr.env as Relayarr reads it (spaces around it and quotes are no part of it), or what it is without one.
setting() {
    set_to=$(sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$settings" 2> /dev/null | sed -e 's/[[:space:]]*$//' -e 's/^"\(.*\)"$/\1/' | tail -n 1)
    printf '%s\n' "${set_to:-$2}"
}
# The settings that say where movies, shows and downloads are: an install from before has one folder for all of them, the first.
library_settings() {
    if [ -n "$(setting RELAYARR_MEDIA '')" ] || [ -z "$(setting RELAYARR_MOVIES_FOLDER '')" ]; then echo RELAYARR_MEDIA; fi
    for one in RELAYARR_MOVIES_FOLDER RELAYARR_TV_FOLDER RELAYARR_DOWNLOADS_FOLDER; do
        [ -z "$(setting $one '')" ] || echo $one
    done
}
# What the folder in setting $1 is called.
called() { case $1 in RELAYARR_MEDIA) echo library ;; RELAYARR_MOVIES_FOLDER) echo movies ;; RELAYARR_TV_FOLDER) echo TV ;; *) echo downloads ;; esac; }
# $1's real path, every link in it followed, as far as it exists. Fails for one that can't be known: through a link to nothing,
# or back out of a folder that isn't there, or one that isn't a whole path.
real() {
    case $1 in /*) ;; *) return 1 ;; esac
    there=$1 rest=''
    until [ -d "$there" ]; do
        [ ! -L "$there" ] || return 1
        rest=/${there##*/}$rest
        there=${there%/*}
        there=${there:-/}
    done
    case $rest/ in */../* | */./*) return 1 ;; esac
    there=$(cd "$there" && pwd -P) || return 1
    there=${there%/}$rest
    printf '%s' "${there:-/}"
}
# Whether $1, a real path, is folder $2 or in it, whatever letter case either is in: the same folder, not the same name.
inside() {
    up=$1
    while :; do
        [ ! "$up" -ef "$2" ] || return 0
        [ "$up" != / ] && [ -n "$up" ] || return 1
        up=${up%/*}
        up=${up:-/}
    done
}

case ${1:-} in '' | --data) ;; *) fail "Usage: uninstall [--data]" ;; esac
[ "$(id -u)" != 0 ] || fail "Couldn't uninstall Relayarr. Uninstall it again without sudo."

# Where the library is, all of it seen to before anything is stopped or deleted.
unsafe=''
for name in $(library_settings); do
    media=$(setting "$name" "$HOME/Media") whole=''
    case $media in
        /*) if whole=$(real "$media") && inside "$whole" "$data"; then unsafe="Your $(called "$name") folder, $media, is in it."; fi ;;
        *) unsafe="Your $(called "$name") folder in $settings is $media, which isn't a whole path, so it could be in it." ;;
    esac
    # What goes whatever they ask.
    for folder in "$data/program" "$data/program.old" "$data/program.new" "$data/program.done" "$data/launcher" "$data/apps"; do
        [ ! -d "$folder" ] || [ -z "$whole" ] || ! inside "$whole" "$folder" ||
            fail "Couldn't uninstall Relayarr. Your $(called "$name") folder, $media, is in its program, which would be deleted. Move it somewhere else first."
    done
done
if [ "${1:-}" = --data ] && [ -n "$unsafe" ]; then
    fail "Couldn't delete Relayarr's data. $unsafe To keep both, uninstall without --data."
fi
if loaded; then
    launchctl bootout "$service" 2> /dev/null || true
    waited=0
    while loaded; do
        [ $waited -lt 60 ] || fail "Couldn't stop Relayarr. Restart this Mac, then try again."
        sleep 1
        waited=$((waited + 1))
    done
fi
# What they allowed it to read, which macOS would otherwise keep in its list.
tccutil reset All "$label" > /dev/null 2>&1 || true
rm -f "$HOME/Library/LaunchAgents/$label.plist"
# What each app runs from is read-only.
[ ! -d "$data/apps" ] || chmod -R u+w "$data/apps"
if [ "${1:-}" = --data ]; then
    rm -rf "$data"
    echo "Relayarr and its data are deleted. Your movies and shows are kept."
    exit 0
fi
rm -rf "$data/program" "$data/program.new" "$data/program.old" "$data/program.done" "$data/launcher"
# The apps' programs, not their keys (keys.json), which are needed with their data.
for folder in "$data/apps"/* "$data/apps"/.[!.]*; do
    [ ! -d "$folder" ] || [ -L "$folder" ] || rm -rf "$folder"
done
echo "Relayarr is uninstalled. Your movies and shows weren't touched."
echo "Its settings and history are still in $data."
[ -n "$unsafe" ] || echo "To delete them too: rm -rf '$data'"
