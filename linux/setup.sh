#!/bin/sh
# Installs Relayarr in ~/relayarr, or updates the one there, from the unpacked package this is in (linux/build-package.sh;
# install-linux.sh downloads and checks it, then runs this). Safe to run again: .env, compose.override.yaml and the data,
# which is in the container's own volume, stay as they are. A first install asks which folders movies, shows and downloads
# go in, and install.sh looks for the apps already running.
#
#   setup.sh                  install, or update
#   setup.sh link             the address of Relayarr's page, with the setup code until its account is made
#   setup.sh reset-password   a new password for Relayarr's page
#   setup.sh uninstall        remove Relayarr's container, keeping its data and settings
#
# MOVIES_DIR, TV_DIR and DOWNLOADS_DIR, in its environment, are a first install's folders, or MEDIA_DIR the one all three are in:
# then none is asked for.
set -eu
umask 022

folder=$HOME/relayarr
from=$(cd "$(dirname "$0")/.." && pwd)

# In the folder of an install of this kind, and no other (a copy of the repository has all the rest of it).
mark=$folder/.install-linux

fail() { echo "$1" >&2; exit 1; }
# Whether $1 and $2 are one folder, by whatever links.
same() { [ "$1" = "$2" ] || { [ -d "$1" ] && [ -d "$2" ] && [ "$(cd "$1" && pwd -P)" = "$(cd "$2" && pwd -P)" ]; }; }
here() { curl -q -s --noproxy '*' "$@"; }

# What's in $env, the .env being read or written: the new one, until it's in place.
env=$folder/.env
setting() { sed -n "s/^$1=//p" "$env" 2> /dev/null | tail -n 1; }
# What's on the input, as $env: whole, or not at all.
write_env() { cp -p "$env" "$env.part" && cat > "$env.part" && mv "$env.part" "$env"; }
set_env() {
    [ "$(setting "$1")" != "$2" ] || ! grep -q "^$1=" "$env" || return 0
    { grep -v "^$1=" "$env" || true; printf '%s=%s\n' "$1" "$2"; } | write_env
}

# -- Docker or Podman --------------------------------------------------------------------------------------------------
# $engine and $compose: the one this was installed with, else Docker where whoever runs this may use it, else Podman, else
# Docker with their password.
use_docker() {
    engine="${1:-}docker" kind=docker
    # Podman's own command by Docker's name.
    case $($engine --version 2> /dev/null) in *[Pp]odman*) return 1 ;; esac
    compose=''
    if $engine compose version > /dev/null 2>&1; then compose="$engine compose"
    elif command -v docker-compose > /dev/null 2>&1; then
        # The first Compose can't read this compose.yaml.
        case $(${1:-}docker-compose version --short 2> /dev/null) in '' | 1.* | v1.*) ;; *) compose="${1:-}docker-compose" ;; esac
    fi
    [ -n "$compose" ] || fail "Relayarr needs Docker Compose 2 or newer, which this computer doesn't have. Install it, then run this again: https://docs.docker.com/compose/install/linux/"
}
use_podman() {
    engine=podman kind=podman
    if command -v podman-compose > /dev/null 2>&1; then compose=podman-compose
    # With Docker's Compose behind it, it needs Podman's socket, which may be off: asked for something that uses it.
    elif podman compose ls > /dev/null 2>&1; then compose="podman compose"
    else compose=''; fi
}
find_engine() {
    installed_with=$(setting RELAYARR_ENGINE)
    docker_says='' podman_says='' podman=''
    if [ "$installed_with" != podman ] && command -v docker > /dev/null 2>&1; then
        if docker info > /dev/null 2>&1; then
            if use_docker; then return; fi
        else
            docker_says=$(docker info 2>&1 > /dev/null) || true
            docker_says=${docker_says:-nothing}
        fi
    fi
    if [ "$installed_with" != docker ] && command -v podman > /dev/null 2>&1; then
        if podman info > /dev/null 2>&1; then
            podman=1
            use_podman
            [ -z "$compose" ] || return 0
        else
            podman_says=$(podman info 2>&1 > /dev/null) || true
            podman_says=${podman_says:-nothing}
        fi
    fi
    case $docker_says in
        *"permission denied"*)
            command -v sudo > /dev/null 2>&1 || fail "$(id -un) can't use Docker on this computer. Run this again as someone who can."
            echo "Only an administrator can use Docker on this computer. Enter your password if it's asked for."
            sudo docker info > /dev/null 2>&1 || fail "Couldn't use Docker. Check that it's running, then run this again as someone who can use sudo."
            use_docker "sudo "
            # Building can take longer than sudo remembers a password.
            (while sleep 50 && kill -0 $$; do sudo -n -v || exit; done) < /dev/null > /dev/null 2>&1 &
            awake=$!
            return
            ;;
        *"daemon running"* | *"daemon is running"* | *"Cannot connect to the Docker daemon"*)
            fail "Docker isn't running on this computer. Start it, then run this again."
            ;;
    esac
    [ -z "$podman" ] || fail "Relayarr needs podman-compose, which this computer doesn't have. Install it, then run this again."
    [ -z "$docker_says" ] || fail "Docker isn't working on this computer. Once it does, run this again. It said: $docker_says"
    [ -z "$podman_says" ] || fail "Podman isn't working on this computer. Once it does, run this again. It said: $podman_says"
    fail "Relayarr needs Docker or Podman, which this computer doesn't have. Install Docker, then run this again: https://docs.docker.com/engine/install/"
}
awake=''
# What's undone however this ends.
undo() { :; }
ended() {
    trap '' HUP INT TERM
    [ -z "$awake" ] || kill "$awake" 2> /dev/null || true
    undo
}
trap ended EXIT
trap 'exit 1' HUP INT TERM

# -- Its page ------------------------------------------------------------------------------------------------------------
# Where its page is, as .env publishes it: <port>:<port>, or with an address before.
find_page() {
    published=$(setting RELAYARR_PUBLISH)
    published=${published:-8789:8789}
    port=${published%:*}
    at=''
    case $port in *:*) at=${port%:*} port=${port##*:} ;; esac
    case $at in '' | 0.0.0.0) at='' ;; esac
    page=http://${at:-localhost}:$port
}
show_links() {
    # Until its account is made, its page goes to where it is, with the code that takes.
    code=''
    case $(here -o /dev/null -w '%{redirect_url}' --max-time 5 "$page/") in */welcome*) code=$(setting RELAYARR_SETUP_CODE) ;; esac
    if [ -n "$code" ]; then
        echo "To set it up, open this on this computer:"
        page="$page/welcome?code=$code"
    else
        echo "On this computer:"
    fi
    echo "  $page"
    address=$(ip route get 1.1.1.1 2> /dev/null | awk '{for (i = 1; i < NF; i++) if ($i == "src") print $(i + 1)}')
    [ -n "$address" ] || address=$(hostname -I 2> /dev/null | awk '{print $1}')
    if [ -z "$at" ] && [ -n "$address" ]; then
        echo "On a phone or computer on the same network:"
        echo "  http://$address:$port${code:+/welcome?code=$code}"
    fi
}

# -- What's asked of one that's installed ------------------------------------------------------------------------------
case ${1:-} in
    '') ;;
    link)
        find_page
        here -f --max-time 3 -o /dev/null "$page/health" || fail "Relayarr isn't running. To start it, run the command that installed it again."
        show_links
        exit
        ;;
    reset-password)
        find_engine
        cd "$folder"
        $compose exec relayarr relayarr reset-password
        exit
        ;;
    uninstall)
        find_engine
        cd "$folder"
        $compose down || fail "Couldn't uninstall Relayarr."
        echo
        echo "Relayarr is uninstalled. Your library is as it was."
        echo "Its settings and data are still here, for if you install it again. To delete them too:"
        echo "  $engine volume rm relayarr_relayarr-data && $engine image rm localhost/relayarr:latest && rm -rf '$folder'"
        exit
        ;;
    *) fail "Unknown: $1. Use link, reset-password or uninstall." ;;
esac

case $(uname -m) in
    x86_64 | amd64 | aarch64 | arm64) ;;
    *) fail "Relayarr needs a 64-bit Intel, AMD or ARM computer. This one is $(uname -m)." ;;
esac
find_engine

# One that's here already, installed another way: left as it is.
for container in $($engine ps -a -q --filter label=com.docker.compose.project=relayarr 2> /dev/null); do
    at=$($engine inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container" 2> /dev/null || true)
    [ -n "$at" ] || continue
    if [ -e "$mark" ] && same "$at" "$folder"; then continue; fi
    # Only their own: one in someone else's home may just be closed to them.
    [ "$at" != "$folder" ] || [ -e "$folder" ] || fail "There's a Relayarr on this computer whose folder, $at, is gone. Nothing was changed. To remove it, run this, then run this installer again. Its data stays.
  $engine rm -f $container"
    echo "Relayarr is already installed on this computer, in $at. Nothing was changed."
    echo "It updates itself. To install it again, run ./install.sh in that folder."
    exit 0
done
if [ ! -e "$mark" ]; then
    [ ! -e "$folder/.git" ] || fail "There's a copy of Relayarr's repository in $folder. Nothing was changed. To install from it, run ./install.sh in that folder."
    [ ! -e "$folder" ] || [ -z "$(ls -A "$folder" 2> /dev/null || echo unreadable)" ] ||
        fail "Couldn't install Relayarr. There's already something else in $folder. Move or rename that folder, then run this again."
fi

# $1: a port. Whether nothing here answers on it.
free() {
    tried=0
    here -o /dev/null --max-time 2 "http://127.0.0.1:$1/" || tried=$?
    [ $tried = 7 ]
}
first=''
[ -f "$folder/.env" ] || first=1
if [ -n "$first" ]; then
    case $(here -f --max-time 3 http://127.0.0.1:8789/health) in
        *'"app":"relayarr"'*) fail "Another Relayarr is already running on this computer. Nothing was changed." ;;
    esac
    for port in 8789 8790 8791 8792 8793 8794 8795 8796 8797 8798; do
        free $port || fail "Couldn't install Relayarr. Another program on this computer is using port $port. Stop that program, then run this again."
    done
fi

# Rootless, the container's root is whoever runs this, and its other users are nobody here: what Relayarr writes would
# be someone else's. So it runs as that root.
rootless=''
if [ $kind = podman ]; then
    [ "$(podman info --format '{{.Host.Security.Rootless}}')" != true ] || rootless=1
else
    case $($engine info --format '{{.SecurityOptions}}' 2> /dev/null) in *rootless*) rootless=1 ;; esac
fi

# -- The folders movies, shows and downloads go in, on a first install -------------------------------------------------
# $1 with ~ as the home folder, and no / at its end.
tidy() {
    case $1 in '~') set -- "$HOME" ;; '~/'*) set -- "$HOME/${1#??}" ;; esac
    while [ "$1" != / ] && [ "${1%/}" != "$1" ]; do set -- "${1%/}"; done
    printf '%s' "$1"
}
up() { case $1 in /*/*) printf '%s' "${1%/*}" ;; *) printf / ;; esac; }
# $1, or the nearest folder it would be in that's there.
nearest() {
    near=$1
    until [ -d "$near" ]; do near=$(up "$near"); done
    printf '%s' "$near"
}
# $1, a folder; or, where it's a whole drive, a folder on it named $2.
on_drive() {
    if [ -d "$1" ] && [ "$1" != / ] && [ "$(stat -c %d "$1")" != "$(stat -c %d "$1/..")" ]; then printf '%s/%s' "$1" "$2"; else printf '%s' "$1"; fi
}
# Whether $1 is on another computer.
far() { case $(stat -f -c %T "$(nearest "$1")") in nfs* | cifs | smb* | fuse.sshfs | afs | ceph) ;; *) return 1 ;; esac; }
# Whether folder $1 is $2, or in it.
inside() { case $1/ in "$2"/*) ;; *) return 1 ;; esac; }
# Where downloads go for movies in $1: beside them, so finishing one is only a move. On this computer, in any case.
downloads_for() { if far "$1"; then printf '%s/Relayarr downloads' "$suggested"; else printf '%s/Relayarr downloads' "$(up "$1")"; fi; }
# The folder this computer adds drives in as they're connected, for $1, on one of them; nothing for any other, nor for
# one in /etc/fstab, whose folder is always there.
added_in() {
    added=$(printf '%s/' "$1" | sed -En 's#^((/run)?/media/[^/]+/[^/]+)/.*#\1#p')
    if [ -n "$added" ] && ! in_fstab "$added" && ! in_fstab "${added%/*}"; then printf '%s' "${added%/*}"; fi
}
in_fstab() { findmnt --fstab -no TARGET --mountpoint "$1" > /dev/null 2>&1; }
# Whether $1 is where a drive is now.
is_drive() { [ -d "$1" ] && [ "$(stat -c %d "$1")" != "$(stat -c %d "$1/..")" ]; }
# Why $1 can't be one of them, $2 being one to suggest, and $3 whether Relayarr writes beside it too; nothing when it can.
folder_problem() {
    case $1 in
        /*) ;;
        *) echo "Give the whole path of a folder, such as $2."; return ;;
    esac
    case $1/ in */../* | */./*) echo "Give the whole path of a folder, such as $2."; return ;; esac
    # Compose reads these as its own in a folder's name.
    case $1 in *:* | *,* | *'$'* | *'"'* | *"'"* | *'\'* | *'#'*) echo "Choose a folder without any of : , \$ \" ' \\ # in its name."; return ;; esac
    if [ -e "$1" ] && [ ! -d "$1" ]; then echo "$1 isn't a folder. Choose a folder."; return; fi
    drives=$(added_in "$1")
    case $drives in
        "/media/$(id -un)" | /run/media/*)
            drive=${1#"$drives"/}
            drive=${drive%%/*}
            is_drive "$drives/$drive" || { echo "The drive $drive isn't connected. Connect it, or choose another folder."; return; }
            ;;
    esac
    # The folder it's in is Relayarr's to use too, for what it keeps beside it: never the whole home folder, or the system's.
    for look in "$1" "$(up "$1")"; do
        whole=$(cd "$look" 2> /dev/null && pwd -P || echo "$look")
        case $whole in
            / | /home | /root | /etc | /etc/* | /usr | /usr/* | /var | /boot | /boot/* | /dev | /dev/* | /proc | /proc/* | /sys | /sys/* | /run | "$HOME")
                echo "Relayarr keeps its own folders beside this one, so choose one that's in a folder just for your library, such as $2."
                return
                ;;
            "$folder" | "$folder"/*) echo "$1 is in Relayarr's own folder. Choose another, such as $2."; return ;;
        esac
    done
    if [ -n "$snap" ]; then
        case $whole/ in "$HOME"/* | "$(cd "$HOME" && pwd -P)"/*) ;; *) echo "This computer's Docker, a snap, can only use folders in your home folder. Choose one there, such as $HOME/Media/${2##*/}."; return ;; esac
    fi
    # With root, its container makes one that isn't there.
    if [ -n "$rootless" ] && ! { mkdir -p "$1" 2> /dev/null && [ -w "$1" ]; }; then echo "Can't make or write in $1. Choose another folder, such as $HOME/Media/${2##*/}."
    elif [ -n "$rootless" ] && [ -n "${3:-}" ] && [ ! -w "$(up "$1")" ]; then echo "Relayarr keeps deleted files beside this folder, and can't write in $(up "$1"). Choose another folder, such as $HOME/Media/${2##*/}."; fi
}
movies_problem() { folder_problem "$1" "$suggested/movies" beside; }
tv_problem() {
    if [ "$1" = "$movies" ]; then echo "Choose a different folder for TV. In the same one, Couchdog couldn't tell movies from shows."
    elif inside "$1" "$movies" || inside "$movies" "$1"; then echo "Choose a folder for TV that isn't inside your movies folder, or around it. Couchdog would find the same files twice."
    else folder_problem "$1" "$suggested/tv" beside; fi
}
downloads_problem() {
    for other in "$movies" "$tv"; do
        if inside "$1" "$other" || inside "$other" "$1"; then echo "Choose a downloads folder that isn't your movies or TV folder, or inside one. Couchdog would show downloads that aren't finished."; return; fi
    done
    if far "$1"; then echo "Choose a downloads folder on a drive in this computer. Finished downloads are then moved to your movies and TV folders."; return; fi
    folder_problem "$1" "$suggested/Relayarr downloads"
}
# Asks for folder $1 (movies, tv, downloads) until one will do, $2 being the one Enter takes: in $answer.
ask_folder() {
    while :; do
        printf 'Folder: '
        read -r answer || fail "Couldn't install Relayarr. No folder was chosen."
        answer=$(tidy "${answer:-$2}")
        given=$answer
        case $1 in movies) answer=$(on_drive "$answer" Movies) ;; tv) answer=$(on_drive "$answer" TV) ;; *) answer=$(on_drive "$answer" "Relayarr downloads") ;; esac
        problem=$("$1_problem" "$answer")
        [ -n "$problem" ] || break
        echo "$problem"
    done
    [ "$given" = "$answer" ] || echo "That's a whole drive, so Relayarr uses a folder on it: $answer"
    echo
}
# Folder $1 as the container sees it.
in_container() {
    if inside "$1" "$media"; then printf '/data%s' "${1#"$media"}"
    elif [ -n "$tv_dir" ] && inside "$1" "$tv_dir"; then printf '/tv%s' "${1#"$tv_dir"}"
    else printf '/downloads%s' "${1#"$downloads_dir"}"; fi
}
snap=''
if [ $kind = docker ]; then case $(command -v docker) in /snap/* | /var/lib/snapd/*) snap=1 ;; esac; fi
if [ -n "$first" ]; then
    # Where Couchdog, on this computer, looks by itself.
    suggested=/srv/media
    for candidate in /srv/media /mnt/media /media/media; do
        if [ -d "$candidate" ]; then suggested=$candidate; break; fi
    done
    # Without an administrator's rights, one that can be made.
    [ -z "$rootless" ] || { mkdir -p "$suggested" 2> /dev/null && [ -w "$suggested" ]; } || suggested=$HOME/Media
    [ -z "$snap" ] || suggested=$HOME/Media
    media=$(tidy "${MEDIA_DIR:-$suggested}")
    if [ -z "${MEDIA_DIR:-}${MOVIES_DIR:-}${TV_DIR:-}" ] && [ -t 0 ] && [ -t 1 ]; then
        echo
        echo "Which folder should your movies go in?"
        echo "Press Enter to use $media/movies, or type another folder's whole path. Files already in it stay as they are."
        ask_folder movies "$media/movies"
        movies=$answer
        tv=$media/tv
        # Beside the movies, where that's elsewhere.
        [ "$(up "$movies")" = "$media" ] || tv=$(up "$movies")/TV
        echo "Which folder should your TV shows go in? It can be on another drive."
        echo "Press Enter to use $tv."
        ask_folder tv "$tv"
        tv=$answer
        downloads=$(downloads_for "$movies")
        echo "Where should downloads go until they're finished? It's quickest on the same drive as your movies."
        echo "Press Enter to use $downloads."
        ask_folder downloads "$downloads"
        downloads=$answer
        echo "If you already have Sonarr or Radarr, they keep their own folders. These are only for apps Relayarr installs."
        echo
    else
        movies=$(on_drive "$(tidy "${MOVIES_DIR:-$media/movies}")" Movies)
        tv=$(on_drive "$(tidy "${TV_DIR:-$media/tv}")" TV)
        downloads=$(on_drive "$(tidy "${DOWNLOADS_DIR:-$(downloads_for "$movies")}")" "Relayarr downloads")
        for each in movies tv downloads; do
            eval "answer=\$$each"
            problem=$("${each}_problem" "$answer")
            [ -z "$problem" ] || fail "Couldn't install Relayarr. $problem"
        done
    fi
    # The container is given the folder each is in. One for all of them where it can be: two are two drives to it, and a
    # finished download would be copied from one to the other.
    media=$(up "$movies") tv_dir=$(up "$tv") downloads_dir=$(up "$downloads") mounts=''
    # For a drive this computer adds as it's connected, the folder it's added in, which the container sees it come and go in.
    # Given the drive itself, Docker would make a folder in its place when it's away, and the drive would come back as another.
    for each in media tv_dir downloads_dir; do
        eval "drives=\$(added_in \"\$$each\")"
        # The kernel shows it only what's in a shared mount, as all are where systemd runs.
        [ -n "$drives" ] && findmnt -no PROPAGATION --target "$drives" 2> /dev/null | grep -q shared || continue
        eval "$each=\$drives"
        mounts="$mounts:$drives:"
    done
    if inside "$media" "$tv_dir"; then media=$tv_dir; fi
    if inside "$media" "$downloads_dir"; then media=$downloads_dir; fi
    if inside "$tv_dir" "$media"; then tv_dir=''; fi
    if inside "$downloads_dir" "$media" || { [ -n "$tv_dir" ] && inside "$downloads_dir" "$tv_dir"; }; then downloads_dir=''; fi
    mount_of() { case $mounts in *":${1:-none}:"*) echo rslave ;; esac; }
    # Relayarr writes as whoever's the library is: whoever runs this, or its owner where root does.
    PUID=$(id -u) PGID=$(id -g)
    if [ -n "$rootless" ]; then PUID=0 PGID=0
    elif [ "$PUID" = 0 ]; then
        PUID=1000 PGID=1000
        owned=$(nearest "$movies")
        if [ "$(stat -c %u "$owned")" != 0 ]; then PUID=$(stat -c %u "$owned") PGID=$(stat -c %g "$owned"); fi
    fi
fi

# -- Its files ---------------------------------------------------------------------------------------------------------
# The new ones and their .env are got ready, and the image built from them, in .new. Nothing that's there is touched
# until then, and stopped at any point after, running this again goes on from there: each file it replaces is in the package.
# compose.yaml goes before linux/, which has the release's as it came: stopped between the two, it's still known for what it is.
files="compose.yaml app bin launcher linux src windows install.sh .env.example entrypoint.sh .dockerignore Dockerfile LICENSE"
new=$folder/.new
if [ -n "$first" ]; then couldnt="Couldn't install Relayarr."; else couldnt="Couldn't update Relayarr. The one you have is as it was."; fi
running=$(cat "$new/pid" 2> /dev/null || true)
if [ -n "$running" ] && tr '\0' ' ' < "/proc/$running/cmdline" 2> /dev/null | grep -q 'setup\.sh'; then
    fail "Relayarr is already being installed or updated on this computer. Wait until that's done."
fi
undo() {
    rm -rf "$new"
    # Nothing of a first install is left.
    if [ -n "$first" ] && [ "$(ls -A "$folder")" = "${mark##*/}" ]; then
        rm -f "$mark"
        rmdir "$folder" 2> /dev/null || true
    fi
}
mkdir -p "$folder" 2> /dev/null && [ -w "$folder" ] || fail "$couldnt Can't write in $folder."
echo "Installed by install-linux.sh, which updates it." > "$mark"
rm -rf "$new"
mkdir "$new"
echo $$ > "$new/pid"
for file in $files; do cp -R "$from/$file" "$new/$file" || fail "$couldnt Check that this computer has enough free space, then try again."; done
if [ -n "$first" ]; then
    # Looks for the apps already running, and writes .env. Starting it is below.
    RELAYARR_ENGINE=$engine RELAYARR_COMPOSE=$compose RELAYARR_ONLY_SETTINGS=1 PUID=$PUID PGID=$PGID \
        MEDIA_DIR=$media TV_DIR=$tv_dir DOWNLOADS_DIR=$downloads_dir \
        MEDIA_MOUNT=$(mount_of "$media") TV_MOUNT=$(mount_of "$tv_dir") DOWNLOADS_MOUNT=$(mount_of "$downloads_dir") RELAYARR_MOVIES_FOLDER=$(in_container "$movies") \
        RELAYARR_TV_FOLDER=$(in_container "$tv") RELAYARR_DOWNLOADS_FOLDER=$(in_container "$downloads") "$new/install.sh"
else
    cp -p "$folder/.env" "$new/.env"
fi
env=$new/.env
if [ -n "$first" ]; then
    set_env RELAYARR_ENGINE $kind
    if [ $kind = docker ]; then set_env RELAYARR_THIS_MACHINE host.docker.internal:host-gateway; else set_env RELAYARR_RESTART always; fi
    # This computer's time zone, as what it does at night goes by it.
    zone=$(timedatectl show -p Timezone --value 2> /dev/null || true)
    [ -n "$zone" ] || zone=$(readlink -f /etc/localtime 2> /dev/null | sed -n 's|.*/zoneinfo/||p')
    case $zone in '' | *[!A-Za-z0-9/_+-]*) ;; *) set_env TZ "$zone" ;; esac
fi
# Compose takes these from whoever runs this before .env: only a first install's count, and they're in .env now.
unset MEDIA_DIR TV_DIR DOWNLOADS_DIR PUID PGID MEDIA_MOUNT TV_MOUNT DOWNLOADS_MOUNT
# The folders the container is given that are on a drive this computer adds as it's connected, each given as it is.
given_drives() {
    for each in MEDIA TV DOWNLOADS; do
        on=$(setting ${each}_DIR)
        [ -z "$(added_in "$on")" ] || [ "$(setting ${each}_MOUNT)" = rslave ] || echo "$on"
    done
}
ours="# Written by Relayarr's installer (delete this line to keep the next one as it is):"
# What .env has whatever it was: run again on the one there just before it's replaced.
complete_env() {
    # A Couchdog on this computer, by each address it may give for itself: it pairs only at one Relayarr has been told, as
    # what comes from this computer looks the same whoever sent it. Written again each time, for the addresses it has now,
    # unless there's a line of theirs (one that isn't under this one's own).
    told=http://host.docker.internal:8787
    for address in $(hostname -I 2> /dev/null || ip -4 -o addr show scope global 2> /dev/null | awk '{sub("/.*", "", $4); print $4}'); do
        case $address in *:*) ;; *) told=$told,http://$address:8787 ;; esac
    done
    awk -v name=RELAYARR_COUCHDOG_ADDRESSES= -v ours="$ours" -v told="$told" '
        $0 == ours { marked = 1; next }
        marked && index($0, name) == 1 { marked = 0; next }
        { marked = 0; print }
        index($0, name) == 1 && length($0) > length(name) { theirs = 1 }
        END { if (!theirs) { print ours; print name told } }
    ' "$env" | write_env
    # Started without the drive, Docker would make an empty folder in its place: so Relayarr doesn't start itself again to look.
    if [ -n "$(given_drives)" ] && [ -z "$(setting RELAYARR_STARTS_AGAIN)" ]; then set_env RELAYARR_STARTS_AGAIN false; fi
    # podman-compose gives a setting .env doesn't name as the text in compose.yaml, ${...} and all. So they're named, blank,
    # before the rest: the last one of a name counts, so theirs does.
    if [ $kind = podman ]; then
        blank=$(sed -n 's/^ *[A-Z_]*: \${\([A-Z_]*\):-.*/\1/p' "$new/compose.yaml" | sort -u | while read -r name; do
            grep -q "^$name=" "$env" || echo "$name="
        done)
        if [ -n "$blank" ]; then
            { echo "# Podman needs these named. Set any of them further down."; echo "$blank"; echo; cat "$env"; } | write_env
        fi
    fi
}
complete_env

# -- Start it ----------------------------------------------------------------------------------------------------------
if [ -n "$first" ]; then echo "Setting up Relayarr. This takes a few minutes."; else echo "Updating Relayarr. This takes a few minutes."; fi
log=$(mktemp)
old_image=$($engine images -q localhost/relayarr:latest 2> /dev/null | head -n 1)
build() {
    # podman-compose doesn't always say when it failed. Docker's build needs Buildx, where most of its Composes don't.
    if [ $kind = podman ]; then podman build -t localhost/relayarr:latest "$new"; else (cd "$new" && $compose build); fi
}
if ! build > "$log" 2>&1; then
    if [ $kind = docker ] && grep -qi buildx "$log" && ! $engine buildx version > /dev/null 2>&1; then
        fail "$couldnt It needs Docker Buildx, which this computer doesn't have. Install it, then run this again: https://docs.docker.com/go/buildx/"
    fi
    tail -n 15 "$log" >&2
    fail "$couldnt Check this computer's connection and free space, then run this again. What happened is in $log."
fi

# A compose.yaml they've changed stays while the release's hasn't; else it's kept beside. One that's as it came is
# the same as the one in linux/.
theirs=$folder/compose.yaml came=$folder/linux/compose.yaml
if [ -f "$theirs" ] && ! cmp -s "$theirs" "$new/compose.yaml" && ! cmp -s "$theirs" "$came"; then
    if cmp -s "$came" "$new/linux/compose.yaml"; then
        cp "$theirs" "$new/compose.yaml"
    else
        kept=$theirs.before another=1
        while [ -e "$kept" ]; do another=$((another + 1)) kept=$theirs.before$another; done
        cp "$theirs" "$kept"
        echo "This update replaced compose.yaml, which you had changed. Yours is in ${kept##*/}."
        echo "Put your changes in compose.override.yaml instead, which updates never touch."
    fi
fi
# As it is now: they may have changed it since.
if [ -z "$first" ]; then
    cp -p "$folder/.env" "$new/.env"
    complete_env
fi
undo() { :; }
trap '' HUP INT TERM
mv "$new/.env" "$folder/.env"
env=$folder/.env
for file in $files; do
    [ ! -d "$new/$file" ] || rm -rf "${folder:?}/$file"
    mv -f "$new/$file" "$folder/$file"
done
rm -rf "$new"
trap 'exit 1' HUP INT TERM

cd "$folder"
# podman-compose says it's up when it isn't, and starts the one that's there again for a newer image unless it's told not to.
anew=''
[ $kind = docker ] || [ -n "$first" ] || anew=--force-recreate
started() { [ -n "$($engine ps -a -q --filter label=com.docker.compose.project=relayarr 2> /dev/null)" ]; }
if ! $compose up -d $anew > "$log" 2>&1 || ! started; then
    tail -n 15 "$log" >&2
    fail "Couldn't start Relayarr. Once you've put right what's above, run this again. All of it is in $log."
fi
rm -f "$log"

find_page
waited=0
until here -f --max-time 3 "$page/health" 2> /dev/null | grep '"app":"relayarr"' > /dev/null; do
    [ $waited -lt 180 ] || fail "Relayarr was started, but it isn't answering. To see why, run: cd '$folder' && $compose logs relayarr"
    sleep 1
    waited=$((waited + 1))
done

# The image before, which nothing uses now.
new_image=$($engine images -q localhost/relayarr:latest 2> /dev/null | head -n 1)
[ -z "$old_image" ] || [ "$old_image" = "$new_image" ] || $engine image rm "$old_image" > /dev/null 2>&1 || true

echo
echo "Relayarr is running."
echo
show_links
echo
# Folder $1, as the container sees it, where it is on this computer.
on_computer() {
    case $1 in
        /tv/*) printf '%s%s' "$(setting TV_DIR)" "${1#/tv}" ;;
        /downloads/*) printf '%s%s' "$(setting DOWNLOADS_DIR)" "${1#/downloads}" ;;
        *) printf '%s%s' "$(setting MEDIA_DIR)" "${1#/data}" ;;
    esac
}
if [ -n "$(setting RELAYARR_MOVIES_FOLDER)" ]; then
    echo "Your folders:"
    echo "  Movies: $(on_computer "$(setting RELAYARR_MOVIES_FOLDER)")"
    echo "  TV: $(on_computer "$(setting RELAYARR_TV_FOLDER)")"
    echo "  Downloads: $(on_computer "$(setting RELAYARR_DOWNLOADS_FOLDER)")"
else
    echo "Your library folder:"
    echo "  $(setting MEDIA_DIR)"
fi
echo
drives=$(given_drives)
if [ -n "$drives" ]; then
    echo "These are on a drive this computer adds when it's connected:"
    echo "$drives" | sed 's/^/  /'
    echo "If the drive is ever disconnected, connect it, then run: cd '$folder' && $compose restart"
    echo "For a way around that, see \"When a drive is missing\" at https://github.com/relayarr/relayarr"
    echo
fi
echo "Relayarr's settings are in $folder/.env."
if [ $kind = podman ] && command -v systemctl > /dev/null 2>&1; then
    at_boot=''
    if [ -z "$rootless" ]; then
        systemctl is-enabled podman-restart.service > /dev/null 2>&1 || at_boot="systemctl enable podman-restart.service"
    elif ! systemctl --user is-enabled podman-restart.service > /dev/null 2>&1 || [ ! -e "/var/lib/systemd/linger/$(id -un)" ]; then
        at_boot="systemctl --user enable podman-restart.service && loginctl enable-linger"
    fi
    if [ -n "$at_boot" ]; then
        echo
        echo "To start Relayarr when this computer restarts, run:"
        echo "  $at_boot"
    fi
fi
