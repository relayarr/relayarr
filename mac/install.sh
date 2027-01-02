#!/bin/sh
# Installs Relayarr for whoever runs this on their Mac, or updates it, from the unpacked package this is in
# (mac/build-package.sh; install-mac.sh downloads and checks it, then runs this): as themselves, never with sudo, and safe
# to run again. What Relayarr and its apps keep is never changed. A first install asks which folders movies, shows and downloads
# go in, and looks for Sonarr, Radarr, Prowlarr and SABnzbd already running on this Mac, so Relayarr's page offers them.
#
# RELAYARR_MOVIES_FOLDER, RELAYARR_TV_FOLDER and RELAYARR_DOWNLOADS_FOLDER, in its environment, are a first install's folders, or
# RELAYARR_MEDIA the one all of them are in: then none is asked for.
set -eu
# macOS's own programs, never another by the same name first on the PATH of whoever runs this.
PATH=/usr/bin:/bin:/usr/sbin:/sbin
export PATH

label=io.github.relayarr.relayarr
session=gui/$(id -u)
data="$HOME/Library/Application Support/Relayarr"
program="$data/program"
settings="$data/relayarr.env"
agents="$HOME/Library/LaunchAgents"
plist="$agents/$label.plist"
from=$(cd "$(dirname "$0")" && pwd)

fail() { echo "$1" >&2; exit 1; }
loaded() { launchctl print "$session/$label" > /dev/null 2>&1; }
ask() { curl -q -fsS --max-time 3 "$@" 2> /dev/null; }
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

[ "$(id -u)" != 0 ] || fail "Couldn't install Relayarr. Install it again without sudo."
# Over ssh, with nobody signed in as them at the Mac: there's nowhere to run it.
launchctl print "$session" > /dev/null 2>&1 || fail "Couldn't install Relayarr. Sign in on the Mac itself, then install again."

# Another program's installer, run with sudo, can have left a LaunchAgents folder that isn't theirs.
for folder in "$data" "$data/logs" "$agents"; do
    mkdir -p "$folder" 2> /dev/null && [ -w "$folder" ] ||
        fail "Couldn't install Relayarr. Can't write in $folder. Check that the folder is yours and this Mac has enough free space, then try again."
done
chmod 700 "$data"

# -- The folders, on a first install ----------------------------------------------------------------------------
# $media as a whole path: what Finder gives a folder dragged to Terminal, or ~/ for the home folder.
tidy_media() {
    case $media in "'"*"'") media=${media#?}; media=${media%?} ;; esac
    case $media in '~') media=$HOME ;; '~/'*) media=$HOME/${media#??} ;; esac
    while [ "$media" != / ] && [ "${media%/}" != "$media" ]; do media=${media%/}; done
}
# Whether $whole, a real path, is or has in it a folder programs keep their settings in.
holds_settings() {
    for kept in "$HOME/Library/Application Support" "$HOME/Library/Preferences" "$HOME/.config"; do
        [ ! -d "$kept" ] || ! inside "$(real "$kept")" "$whole" || return 0
    done
    return 1
}
# Why $media can't be one of them, $1 being one to suggest ($HOME/Media without); nothing when it can.
media_problem() {
    such=${1:-$HOME/Media}
    case $media in /*) ;; *) echo "Give the whole path of a folder, such as $such."; return ;; esac
    lower=$(printf '%s' "$media" | tr '[:upper:]' '[:lower:]')
    home=$(printf '%s' "$HOME" | tr '[:upper:]' '[:lower:]')
    case $lower in
        / | /volumes | "$home" | "$home/library" | "$home/.config") echo "Choose a folder just for your library, such as $such."; return ;;
        "$home/movies") echo "The Mac's TV app keeps its own folder in Movies. Choose another folder, such as $such."; return ;;
        /volumes/*/*)
            volume=${media#/*/}
            [ -d "/Volumes/${volume%%/*}" ] || { echo "The drive ${volume%%/*} isn't connected. Connect it, or choose another folder."; return; }
            ;;
        /volumes/*) echo "Choose a folder on that drive, not the whole drive, such as $media/Media."; return ;;
    esac
    if { [ -e "$media" ] || [ -L "$media" ]; } && [ ! -d "$media" ]; then echo "$media isn't a folder. Choose a folder."; return; fi
    whole=$(real "$media") || { echo "Give the whole path of a folder, such as $such."; return; }
    # The home folder, or one that has it in it, however it's given.
    if inside "$(real "$HOME")" "$whole"; then echo "Choose a folder just for your library, such as $such."; return; fi
    # Nor one that has other programs' settings in it, which the apps are never let into (MacApart).
    if holds_settings; then echo "Choose a folder just for your library, such as $such."; return; fi
    if [ "$whole" -ef "$HOME/Movies" ]; then echo "The Mac's TV app keeps its own folder in Movies. Choose another folder, such as $such."; return; fi
    if inside "$whole" "$data"; then echo "$media is in Relayarr's own folder. Choose another folder, such as $such."; return; fi
    case $whole in
        /Volumes/*/*) ;;
        /Volumes/*) echo "Choose a folder on that drive, not the whole drive, such as $whole/Media."; return ;;
    esac
    # Where it would be made, while it isn't there.
    nearest=$whole
    until [ -d "$nearest" ]; do nearest=${nearest%/*}; nearest=${nearest:-/}; done
    if [ ! -w "$nearest" ]; then
        drive=$(df -P "$nearest" 2> /dev/null | awk 'NR == 2 {print $1}')
        if [ "${nearest#/Volumes/}" != "$nearest" ] && mount | grep "^$drive on .*read-only" > /dev/null; then
            echo "This Mac can read that drive but not write to it. Drives formatted for Windows (NTFS) are like that. Choose a folder on another drive."
        else
            echo "Can't write in $nearest. Choose another folder, such as $such."
        fi
    fi
}

# $1 and $2 as they really are, whatever links are in them.
within() { inside "$(real "$1" || echo "$1")" "$(real "$2" || echo "$2")"; }
# Whether $media is on another computer: a shared folder's drive is named by it.
far() {
    there=$(real "$media" || echo "$media")
    until [ -d "$there" ]; do there=${there%/*}; there=${there:-/}; done
    case $(df -P "$there" 2> /dev/null | awk 'NR == 2 {print $1}') in //* | *:/*) ;; *) return 1 ;; esac
}
# Why $media can't be folder $1 (movies, tv or downloads), beside those chosen already.
problem_as() {
    case $1 in
        tv)
            if within "$media" "$movies" && within "$movies" "$media"; then echo "Choose a different folder for TV. In the same one, Couchdog couldn't tell movies from shows."; return; fi
            if within "$media" "$movies" || within "$movies" "$media"; then echo "Choose a folder for TV that isn't inside your movies folder, or around it. Couchdog would find the same files twice."; return; fi
            ;;
        downloads)
            for other in "$movies" "$tv"; do
                if within "$media" "$other" || within "$other" "$media"; then echo "Choose a downloads folder that isn't your movies or TV folder, or inside one. Couchdog would show downloads that aren't finished."; return; fi
            done
            if far; then echo "Choose a downloads folder on a drive in this Mac. Finished downloads are then moved to your movies and TV folders."; return; fi
            ;;
    esac
    problem=$(media_problem "$HOME/Media/$(named "$1")")
    if [ -z "$problem" ] && [ "$1" != downloads ]; then
        # Deleted files are kept beside it.
        beside=$(real "$media")
        beside=${beside%/*}
        until [ -d "${beside:-/}" ]; do beside=${beside%/*}; done
        [ -w "${beside:-/}" ] || problem="Relayarr keeps deleted files beside this folder, and can't write in ${beside:-/}. Choose another folder, such as $HOME/Media/$1."
    fi
    echo "$problem"
}
named() { case $1 in downloads) echo "Relayarr downloads" ;; *) echo "$1" ;; esac; }
# $media as it's to be: a folder for $1 on a drive chosen whole.
on_drive() {
    case $media in
        /Volumes/*/*) ;;
        /Volumes/*) [ ! -d "$media" ] || case $1 in movies) media=$media/Movies ;; tv) media=$media/TV ;; *) media="$media/Relayarr downloads" ;; esac ;;
    esac
}
# Where downloads go for the movies folder: beside it, so finishing one is only a move; on this Mac, in any case.
downloads_for_movies() {
    media=$movies
    if far; then echo "$HOME/Media/Relayarr downloads"; else echo "${movies%/*}/Relayarr downloads"; fi
}
# Asks for folder $1 until one will do, $2 being the one Return takes: in $media.
ask_for() {
    while :; do
        printf 'Folder: '
        # Without -r: a folder dragged here has a backslash before each space.
        # shellcheck disable=SC2162
        read media < /dev/tty || fail "Couldn't install Relayarr. No folder was chosen."
        media=${media:-$2}
        tidy_media
        given=$media
        on_drive "$1"
        problem=$(problem_as "$1")
        [ -n "$problem" ] || break
        echo "$problem"
    done
    [ "$given" = "$media" ] || echo "That's a whole drive, so Relayarr uses a folder on it: $media"
    # As it is, where it goes through . or .. (a link is kept: it may be moved on purpose).
    case $media/ in */./* | */../*) media=$(real "$media") ;; esac
    echo
}

movies='' tv='' downloads=''
if [ ! -f "$settings" ]; then
    media=${RELAYARR_MEDIA:-}
    if [ -n "$media" ]; then
        tidy_media
        problem=$(media_problem)
        [ -z "$problem" ] || fail "Couldn't install Relayarr. $problem"
    elif [ -z "${RELAYARR_MOVIES_FOLDER:-}${RELAYARR_TV_FOLDER:-}" ] && [ -t 1 ] && (: < /dev/tty) 2> /dev/null; then
        echo
        echo "Which folder should your movies go in? Files already in it stay as they are."
        echo "Press Return to use $HOME/Media/movies, or drag a folder here from Finder, then press Return."
        ask_for movies "$HOME/Media/movies"
        movies=$media
        tv=$HOME/Media/tv
        # Beside the movies, where that's elsewhere.
        [ "${movies%/*}" = "$HOME/Media" ] || tv=${movies%/*}/TV
        echo "Which folder should your TV shows go in? It can be on another drive."
        echo "Press Return to use $tv."
        ask_for tv "$tv"
        tv=$media
        downloads=$(downloads_for_movies)
        echo "Where should downloads go until they're finished? It's quickest on the same drive as your movies."
        echo "Press Return to use $downloads."
        ask_for downloads "$downloads"
        downloads=$media
        echo "If you already have Sonarr or Radarr, they keep their own folders. These are only for apps Relayarr installs."
        echo
    else
        for each in movies tv downloads; do
            case $each in
                movies) media=${RELAYARR_MOVIES_FOLDER:-$HOME/Media/movies} ;;
                tv) media=${RELAYARR_TV_FOLDER:-$HOME/Media/tv} ;;
                *) downloads=$(downloads_for_movies); media=${RELAYARR_DOWNLOADS_FOLDER:-$downloads} ;;
            esac
            tidy_media
            on_drive $each
            problem=$(problem_as $each)
            [ -z "$problem" ] || fail "Couldn't install Relayarr. $problem"
            case $media/ in */./* | */../*) media=$(real "$media") ;; esac
            case $each in movies) movies=$media ;; tv) tv=$media ;; *) downloads=$media ;; esac
        done
    fi
    # As it is, where it goes through . or .. (a link is kept: it may be moved on purpose).
    case $media/ in */./* | */../*) media=$(real "$media") ;; esac
else
    # Any changed there since. Not whether its drive is connected, which it needn't be to install again.
    for name in $(library_settings); do
        media=$(setting "$name" "$HOME/Media")
        what="Your $(called "$name") folder"
        case $media in
            /*) ;;
            *)
                given=$media
                tidy_media
                case $media in /*) ;; *) media=$HOME/Media ;; esac
                fail "Couldn't install Relayarr. $what in $settings is $given, which isn't a whole path. Write the whole path there, such as $name=$media, then install again."
                ;;
        esac
        if whole=$(real "$media"); then
            if inside "$whole" "$data"; then
                fail "Couldn't install Relayarr. $what, $media, is in Relayarr's own folder. Choose another in $settings ($name)."
            elif holds_settings; then
                fail "Couldn't install Relayarr. $what, $media, has other programs' settings in it. Choose another in $settings ($name)."
            fi
        fi
    done
fi

# Where it listens: every address, unless they've chosen one.
host=$(setting RELAYARR_HOST 0.0.0.0)
case $host in
    0.0.0.0 | ::) host='' ;;
    \[*) ;;
    *:*) host="[$host]" ;;
esac
at=${host:-127.0.0.1}
port=$(setting RELAYARR_PORT 8789)
# Whether who answers at its address is the Relayarr launchd runs here, never another on the same port (one in Docker, say).
ours() {
    runs=$(launchctl print "$session/$label" 2> /dev/null | sed -n 's/^[[:space:]]*pid = //p' | head -n 1)
    [ -n "$runs" ] || return 1
    # Each program listening on the port, as "its process, where". One at the very address answers before one at every address.
    listening=$(lsof -nP -F pn -iTCP:"$port" -sTCP:LISTEN 2> /dev/null | awk '/^p/ {process = substr($0, 2)} /^n/ {print process, substr($0, 2)}')
    there=$(printf '%s\n' "$listening" | awk -v at="$at:$port" '$2 == at {print $1}')
    for process in ${there:-$(printf '%s\n' "$listening" | awk '{print $1}')}; do
        while [ "${process:-0}" -gt 1 ]; do
            [ "$process" != "$runs" ] || return 0
            process=$(ps -o ppid= -p "$process" | tr -d ' ')
        done
    done
    return 1
}
answers() { ask "http://$at:$port/health" | grep '"app":"relayarr"' > /dev/null && ours; }
# Whether it answers within $1 seconds, by the clock: one that takes a connection and says nothing holds up each try.
answers_within() {
    give_up=$(($(date +%s) + $1))
    until answers; do
        [ "$(date +%s)" -lt $give_up ] || return 1
        sleep 1
    done
}
# As long as the launcher gives a start (LAUNCHER_HEALTH_TIMEOUT in its plist).
wait=300

stop() {
    loaded || return 0
    launchctl bootout "$session/$label" 2> /dev/null || true
    waited=0
    while loaded; do
        [ $waited -lt 60 ] || return 1
        sleep 1
        waited=$((waited + 1))
    done
}
# Fails where another program has a port it needs. Relayarr itself is stopped then.
ports_free() {
    case $(ask "http://$at:$port/health") in
        # In Docker, or someone else's who is signed in to this Mac too.
        *'"app":"relayarr"'*) fail "Couldn't install Relayarr. Another Relayarr is already running on this Mac. Stop that one, then install again." ;;
    esac
    # Its page's port, and Couchdog's over HTTPS: it can't start without them. Its apps' pages move to others by themselves.
    ports=$port
    case $(setting RELAYARR_HTTPS on | tr '[:upper:]' '[:lower:]') in
        off | false | no | none | 0) ;;
        *)
            https=$(setting RELAYARR_HTTPS_PORT 8790)
            [ "$https" = 0 ] || ports="$ports $https"
            ;;
    esac
    bare=${at#\[}
    for one in $ports; do
        case $one in *[!0-9]*) continue ;; esac
        if nc -z -G 2 "${bare%\]}" "$one" 2> /dev/null; then
            fail "Couldn't start Relayarr. Another program on this Mac is using port $one. Quit that program, then install again."
        fi
    done
}
# Whatever ends this early, the Relayarr that was there is back in its place, and running. It's there as program.old until the
# new one answers, and while it is, Relayarr moves no app's data to a newer version (Launcher.trusted), which the one put back
# couldn't run.
put_back() {
    # Never stopped half way, by another Ctrl-C or the window closed: what it runs ignores them too.
    trap '' HUP INT TERM
    if [ -e "$program.old" ]; then
        stop || true
        rm -rf "$program"
        mv "$program.old" "$program"
        [ ! -f "$program/$label.plist" ] || mv "$program/$label.plist" "$plist"
    fi
    rm -rf "$program.new" "$settings.new"
    [ ! -f "$plist" ] || [ ! -e "$program" ] || loaded || launchctl bootstrap "$session" "$plist" 2> /dev/null || true
}
rm -rf "$program.done"
# An install cut short before the new program answered (a power cut) left the one before. The new one may have run well since,
# and its apps' data moved on with it: then it's the one to keep, and the one before is done with. Else the one before is back.
if [ -e "$program.old" ]; then
    works=''
    if [ -e "$program" ] && [ -f "$plist" ]; then
        echo "Checking the Relayarr that's here"
        if ! answers; then
            # While another program has its port it can't start, so which of the two works can't be told: both stay as they are.
            trap 'loaded || launchctl bootstrap "$session" "$plist" 2> /dev/null || true' EXIT
            trap 'exit 1' HUP INT TERM
            stop || fail "Couldn't stop Relayarr. Restart this Mac, then install again."
            ports_free
            launchctl bootstrap "$session" "$plist" 2> /dev/null || true
            trap - EXIT HUP INT TERM
        fi
        ! answers_within $wait || works=1
    fi
    if [ -n "$works" ]; then
        mv "$program.old" "$program.done"
        rm -rf "$program.done"
    else
        put_back
    fi
fi
trap put_back EXIT
trap 'exit 1' HUP INT TERM

# The program, copied beside the one there while that one still runs: this is what can fail (a full disk).
rm -rf "$program.new"
mkdir "$program.new"
cp -R "$from/Relayarr.app" "$from/app" "$from/licenses" "$from/update-key.pem" "$from/relayarr" "$from/uninstall.sh" "$program.new/" ||
    fail "Couldn't install Relayarr. Check that this Mac has enough free space, then try again."
# The data folder as text in a plist, and as sed takes it.
folder=$(printf '%s' "$data" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/[\\&|]/\\&/g')
sed "s|@DATA@|$folder|g" "$from/$label.plist" > "$program.new/$label.plist"

# Stopped while what it runs is replaced: asked to, so its apps save what they hold.
stop || fail "Couldn't stop Relayarr. Restart this Mac, then install again."

ports_free

# -- The apps already running, on a first install -----------------------------------------------------------------------
# Only one that answers as itself: a settings file alone may be one removed long ago. Its key is read from its own settings, of
# which there may be two: an older version's too, which the app no longer reads. The one whose key it takes is the one.
# Given on curl's input, as a command's arguments can be read by anyone on the Mac.
takes_key() {
    case $name in
        SABnzbd) printf 'url = "%s/api?mode=queue&limit=1&output=json&apikey=%s"\n' "$url" "$key" | ask -K - | grep '"queue"' > /dev/null ;;
        Prowlarr) printf 'url = "%s/api/v1/system/status"\nheader = "X-Api-Key: %s"\n' "$url" "$key" | ask -K - > /dev/null ;;
        *) printf 'url = "%s/api/v3/system/status"\nheader = "X-Api-Key: %s"\n' "$url" "$key" | ask -K - > /dev/null ;;
    esac
}
find_app() {
    name=$1 usual=$2 upper=$(echo "$1" | tr '[:lower:]' '[:upper:]')
    found='' found_key=''
    for file in "$HOME/Library/Application Support/$name/config.xml" "$HOME/.config/$name/config.xml" "$HOME/Library/Application Support/$name/sabnzbd.ini" ''; do
        port_of='' base='' key=''
        # The last, without settings that can be read: on its usual port.
        if [ -n "$file" ]; then
            [ -r "$file" ] || continue
            case $file in
                *.ini)
                    key=$(sed -n 's/^api_key *= *\([0-9a-zA-Z]*\).*/\1/p' "$file" | head -n 1)
                    port_of=$(sed -n 's/^port *= *\([0-9][0-9]*\).*/\1/p' "$file" | head -n 1)
                    ;;
                *)
                    key=$(sed -n 's:.*<ApiKey>\([0-9a-zA-Z]*\)</ApiKey>.*:\1:p' "$file" | head -n 1)
                    port_of=$(sed -n 's:.*<Port>\([0-9]*\)</Port>.*:\1:p' "$file" | head -n 1)
                    base=$(sed -n 's:.*<UrlBase>/*\([^<"\]*\)</UrlBase>.*:\1:p' "$file" | head -n 1)
                    ;;
            esac
        fi
        url="http://localhost:${port_of:-$usual}${base:+/$base}"
        ask -L "$url/" | grep -i "$name" > /dev/null || continue
        found=${found:-$url}
        if [ -n "$key" ] && takes_key; then
            found=$url found_key=$key
            break
        fi
    done
    [ -n "$found" ] || return 0
    echo "Found $name on this Mac. Relayarr will offer to use it." >&2
    echo "${upper}_URL=$found"
    [ -z "$found_key" ] || echo "${upper}_API_KEY=$found_key"
    echo "${upper}_FOUND=running on this Mac"
}

if [ ! -f "$settings" ]; then
    # It holds the keys read from their apps: theirs alone.
    (
        umask 077
        {
            echo "# Relayarr's settings on this Mac, read when it starts. Install Relayarr again to have it start with a change."
            if [ -n "$movies" ]; then
                echo "RELAYARR_MOVIES_FOLDER=$movies"
                echo "RELAYARR_TV_FOLDER=$tv"
                echo "RELAYARR_DOWNLOADS_FOLDER=$downloads"
            else
                echo "RELAYARR_MEDIA=$media"
            fi
            find_app Sonarr 8989
            find_app Radarr 7878
            find_app Prowlarr 9696
            find_app SABnzbd 8080
        } > "$settings.new"
    )
    mv "$settings.new" "$settings"
fi

if [ -e "$program" ]; then
    # Its launch agent goes with it, to put back with it.
    [ ! -f "$plist" ] || cp "$plist" "$program/"
    mv "$program" "$program.old"
fi
mv "$program.new" "$program"
mv "$program/$label.plist" "$plist"
launchctl enable "$session/$label"
launchctl bootstrap "$session" "$plist" 2> /dev/null || fail "Couldn't start Relayarr. Restart this Mac, then install again."

echo "Starting Relayarr"
# What macOS asks as it starts, on the Mac's screen, which someone may otherwise turn down: the second where its firewall is
# on, which asks nothing when it blocks everything.
echo "For Couchdog to find Relayarr, click Allow if macOS asks to find devices on local networks."
firewall=/usr/libexec/ApplicationFirewall/socketfilterfw
case $($firewall --getblockall 2> /dev/null)$($firewall --getglobalstate 2> /dev/null) in
    *'blocking all'*)
        echo "Other devices can't connect while this Mac's firewall blocks all incoming connections."
        echo "To let them, go to System Settings > Network > Firewall > Options. Turn off Block all incoming connections."
        ;;
    *'State = 1'*) echo "For other devices to connect, click Allow if macOS asks to accept incoming network connections." ;;
esac
if ! answers_within $wait; then
    trap '' HUP INT TERM
    log="Its log: $data/logs/service.log"
    if [ ! -e "$program.old" ]; then
        trap - EXIT
        fail "Relayarr didn't start. $log"
    fi
    echo "The new version didn't start. Going back to the one you had." >&2 || true
    put_back
    trap - EXIT HUP INT TERM
    answers_within $wait || fail "Couldn't update Relayarr. The version you had is back, but it isn't answering either. $log"
    fail "Couldn't update Relayarr. The version you had is back and running. $log"
fi
trap - EXIT HUP INT TERM
# Renamed first, so one half deleted is never taken for one to put back.
[ ! -e "$program.old" ] || mv "$program.old" "$program.done"
rm -rf "$program.done"

echo
echo "Relayarr is running."
echo
# The one-time code that makes its account, there until the account is.
code=$(cat "$data/setup-code" 2> /dev/null || true)
page="http://${host:-localhost}:$port"
if [ -n "$code" ]; then
    page="$page/welcome?code=$code"
    echo "To set it up, open this on this Mac:"
else
    echo "On this Mac:"
fi
echo "  $page"
interface=$(route -n get default 2> /dev/null | awk '/interface:/ {print $2}')
address=$(ipconfig getifaddr "${interface:-en0}" 2> /dev/null || true)
# One address of their choosing is the one just said.
[ -z "$host" ] || address=''
if [ -n "$address" ]; then
    echo "On a phone or computer on the same network:"
    echo "  http://$address:$port${code:+/welcome?code=$code}"
fi
echo
for name in $(library_settings); do
    echo "Your $(called "$name") folder:"
    echo "  $(setting "$name" "$HOME/Media")"
done

# What keeps it running with nobody at the Mac: it starts when they sign in, so an update of macOS that restarts the Mac,
# or a power cut, stops it until someone does. Only what this Mac doesn't do yet is said.
echo
echo "Relayarr runs while you're signed in to this Mac, and keeps it awake while it's plugged in."
if fdesetup isactive > /dev/null 2>&1; then
    echo
    echo "After this Mac restarts, sign in to start Relayarr again."
    echo "FileVault is on, so this Mac can't sign you in automatically."
elif [ "$(defaults read /Library/Preferences/com.apple.loginwindow autoLoginUser 2> /dev/null)" != "$(id -un)" ]; then
    echo
    echo "To start Relayarr when this Mac restarts, turn on automatic login:"
    echo "  Go to System Settings > Users & Groups."
    echo "  Next to \"Automatically log in as\", choose your name."
    echo "Anyone who can get to this Mac can then use it."
fi
# Only a Mac that can (not a laptop) lists it.
if [ "$(pmset -g 2> /dev/null | awk '$1 == "autorestart" {print $2}')" = 0 ]; then
    echo
    echo "To turn this Mac back on after a power cut:"
    echo "  Go to System Settings > Energy."
    echo "  Turn on \"Start up automatically after a power failure\"."
fi

# Setup, in the browser of whoever is installing it at a terminal (a script's run opens nothing), once they've read that:
# the browser covers it.
[ -t 1 ] && [ -n "$code" ] || exit 0
echo
printf 'Press Return to set up Relayarr in your browser. '
read -r _ 2> /dev/null < /dev/tty && open "$page" || true
