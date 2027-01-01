#!/bin/sh
# Uninstalls Relayarr from this Mac, as whoever installed it: the program, the apps' programs it downloaded, and its launch
# agent. People run it as `install-mac.sh uninstall`. What Relayarr and its apps keep (settings, history, keys) stays for a
# later install, unless --data says to delete it too. The library folder is never touched.
set -eu
# macOS's own programs, never another by the same name first on the PATH of whoever runs this.
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH

label=io.github.relayarr.relayarr
service=gui/$(id -u)/$label
data="$HOME/Library/Application Support/Relayarr"

fail() { echo "$1" >&2; exit 1; }
loaded() { launchctl print "$service" > /dev/null 2>&1; }

case ${1:-} in '' | --data) ;; *) fail "Usage: uninstall [--data]" ;; esac
[ "$(id -u)" != 0 ] || fail "Couldn't uninstall Relayarr. Uninstall it again without sudo."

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
rm -rf "$data/program" "$data/program.new" "$data/program.old" "$data/launcher"
# The apps' programs, not their keys (keys.json), which are needed with their data.
for folder in "$data/apps"/* "$data/apps"/.[!.]*; do
    [ ! -d "$folder" ] || [ -L "$folder" ] || rm -rf "$folder"
done
echo "Relayarr is uninstalled. Your data is still in $data."
echo "To delete it too: rm -rf '$data'"
