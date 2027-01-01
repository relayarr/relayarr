#!/bin/sh
# Installs Relayarr in ~/relayarr, or updates the one there, from the unpacked package this is in (linux/build-package.sh;
# install-linux.sh downloads and checks it, then runs this). Safe to run again: .env, compose.override.yaml and the data,
# which is in the container's own volume, stay as they are. A first install asks which folder the library is in, and
# install.sh looks for the apps already running.
#
#   setup.sh                  install, or update
#   setup.sh reset-password   a new password for Relayarr's page
#   setup.sh uninstall        remove Relayarr's container, keeping its data and settings
#
# MEDIA_DIR, in its environment, is a first install's library folder, and then it isn't asked for.
set -eu
umask 022

folder=$HOME/relayarr
from=$(cd "$(dirname "$0")/.." && pwd)

fail() { echo "$1" >&2; exit 1; }
setting() { sed -n "s/^$1=//p" "$folder/.env" 2> /dev/null | tail -n 1; }
set_env() {
    if grep -q "^$1=" "$folder/.env"; then
        kept=$(mktemp)
        awk -v k="$1" -v v="$2" 'index($0, k "=") == 1 { if (!done) print k "=" v; done = 1; next } { print }' "$folder/.env" > "$kept"
        cat "$kept" > "$folder/.env"
        rm -f "$kept"
    else
        printf '%s=%s\n' "$1" "$2" >> "$folder/.env"
    fi
}

# -- Docker or Podman --------------------------------------------------------------------------------------------------
# $engine and $compose: the one this was installed with, else Docker where whoever runs this may use it, else Podman, else
# Docker with their password.
use_docker() {
    engine="${1:-}docker" kind=docker
    # Podman's own command by Docker's name.
    case $($engine --version 2> /dev/null) in *[Pp]odman*) return 1 ;; esac
    if $engine compose version > /dev/null 2>&1; then compose="$engine compose"
    elif command -v docker-compose > /dev/null 2>&1; then compose="${1:-}docker-compose"
    else compose=''; fi
}
use_podman() {
    engine=podman kind=podman
    if command -v podman-compose > /dev/null 2>&1; then compose=podman-compose
    elif podman compose version > /dev/null 2>&1; then compose="podman compose"
    else compose=''; fi
}
find_engine() {
    installed_with=$(setting RELAYARR_ENGINE)
    docker_says='' podman=''
    if [ "$installed_with" != podman ] && command -v docker > /dev/null 2>&1; then
        if docker_says=$(docker info 2>&1 > /dev/null) && docker info > /dev/null 2>&1; then
            if use_docker; then
                [ -n "$compose" ] || fail "Relayarr needs Docker Compose, which this computer doesn't have. Install it, then run this again: https://docs.docker.com/compose/install/linux/"
                return
            fi
        fi
    fi
    if [ "$installed_with" != docker ] && command -v podman > /dev/null 2>&1 && podman info > /dev/null 2>&1; then
        podman=1
        use_podman
        [ -z "$compose" ] || return 0
    fi
    case $docker_says in
        *"permission denied"*)
            if command -v sudo > /dev/null 2>&1; then
                echo "Only an administrator can use Docker on this computer. Enter your password if it's asked for."
                sudo docker info > /dev/null 2>&1 || fail "Couldn't use Docker. Run this again as someone who can."
                use_docker "sudo "
                [ -n "$compose" ] || fail "Relayarr needs Docker Compose, which this computer doesn't have. Install it, then run this again: https://docs.docker.com/compose/install/linux/"
                return
            fi
            fail "$(id -un) can't use Docker on this computer. Run this again as someone who can."
            ;;
        *"Is the docker daemon running"* | *"Cannot connect to the Docker daemon"*)
            fail "Docker isn't running on this computer. Start it, then run this again."
            ;;
    esac
    [ -z "$podman" ] || fail "Relayarr needs podman-compose, which this computer doesn't have. Install it, then run this again."
    fail "Relayarr needs Docker or Podman, which this computer doesn't have. Install Docker, then run this again: https://docs.docker.com/engine/install/"
}

# -- What's asked of one that's installed ------------------------------------------------------------------------------
case ${1:-} in
    '') ;;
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
        echo "  $engine volume rm relayarr_relayarr-data && rm -rf '$folder'"
        exit
        ;;
    *) fail "Unknown: $1. Use reset-password or uninstall." ;;
esac

case $(uname -m) in
    x86_64 | amd64 | aarch64 | arm64) ;;
    *) fail "Relayarr needs a 64-bit Intel, AMD or ARM computer. This one is $(uname -m)." ;;
esac
find_engine

# One that's here already, installed another way: left as it is.
for container in $($engine ps -a -q --filter label=com.docker.compose.project=relayarr 2> /dev/null); do
    at=$($engine inspect --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' "$container" 2> /dev/null || true)
    [ -n "$at" ] && [ "$at" != "$folder" ] || continue
    echo "Relayarr is already installed on this computer, in $at. Nothing was changed."
    echo "It updates itself. To install it again, run ./install.sh in that folder."
    exit 0
done
if [ -e "$folder" ] && [ ! -f "$folder/linux/setup.sh" ] && [ -n "$(ls -A "$folder" 2> /dev/null || echo unreadable)" ]; then
    fail "Couldn't install Relayarr. There's already something else in $folder. Move or rename that folder, then run this again."
fi

# $1: a port. Whether nothing here answers on it.
free() {
    tried=0
    curl -q -s -o /dev/null --max-time 2 "http://127.0.0.1:$1/" || tried=$?
    [ $tried = 7 ]
}
first=''
[ -f "$folder/.env" ] || first=1
if [ -n "$first" ]; then
    case $(curl -q -fsS --max-time 3 http://127.0.0.1:8789/health 2> /dev/null) in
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

# -- The library folder, on a first install ----------------------------------------------------------------------------
# $media with ~ as the home folder, and no / at its end.
tidy_media() {
    case $media in '~') media=$HOME ;; '~/'*) media=$HOME/${media#??} ;; esac
    while [ "$media" != / ] && [ "${media%/}" != "$media" ]; do media=${media%/}; done
}
# Why $media can't be the library folder; nothing when it can.
media_problem() {
    case $media in
        /*) ;;
        *) echo "Give the whole path of a folder, such as $suggested."; return ;;
    esac
    case $media/ in */../* | */./*) echo "Give the whole path of a folder, such as $suggested."; return ;; esac
    # Compose reads these as its own in a folder's name.
    case $media in *:* | *'$'* | *'"'* | *"'"* | *'\'* | *'#'*) echo "Choose a folder without any of : \$ \" ' \\ # in its name."; return ;; esac
    if [ -e "$media" ] && [ ! -d "$media" ]; then echo "$media isn't a folder. Choose a folder."; return; fi
    whole=$(cd "$media" 2> /dev/null && pwd -P || echo "$media")
    case $whole in
        / | /home | /root | /mnt | /media | /srv | /etc | /etc/* | /usr | /usr/* | /var | /boot | /boot/* | /dev | /dev/* | /proc | /proc/* | /sys | /sys/* | /run | "$HOME")
            echo "Choose a folder just for your library, such as $suggested."
            return
            ;;
        "$folder" | "$folder"/*) echo "$media is in Relayarr's own folder. Choose another, such as $suggested."; return ;;
    esac
    if ! ready_media; then echo "Can't make or write in $media. Choose another folder, such as $HOME/Media."; fi
}
# Whether $media is there or can be. With root, Docker makes one that isn't there.
ready_media() {
    [ -z "$rootless" ] || { mkdir -p "$media" 2> /dev/null && [ -w "$media" ]; }
}
if [ -n "$first" ]; then
    # Where Couchdog, on this computer, looks by itself.
    suggested=/srv/media
    for candidate in /srv/media /mnt/media /media/media; do
        if [ -d "$candidate" ]; then suggested=$candidate; break; fi
    done
    # Without an administrator's rights, one that can be made.
    [ -z "$rootless" ] || { mkdir -p "$suggested" 2> /dev/null && [ -w "$suggested" ]; } || suggested=$HOME/Media
    media=${MEDIA_DIR:-}
    if [ -z "$media" ] && [ -t 0 ] && [ -t 1 ]; then
        echo
        echo "Which folder should your movies and shows go in?"
        echo "Press Enter to use $suggested, or type another folder's whole path."
        while :; do
            printf 'Folder: '
            read -r media || fail "Couldn't install Relayarr. No folder was chosen."
            media=${media:-$suggested}
            tidy_media
            problem=$(media_problem)
            [ -n "$problem" ] || break
            echo "$problem"
        done
        echo
    else
        media=${media:-$suggested}
        tidy_media
        problem=$(media_problem)
        [ -z "$problem" ] || fail "Couldn't install Relayarr. $problem"
    fi
    # Relayarr writes as whoever's the library is: whoever runs this, or its owner where root does.
    PUID=$(id -u) PGID=$(id -g)
    if [ -n "$rootless" ]; then PUID=0 PGID=0
    elif [ "$PUID" = 0 ]; then
        PUID=1000 PGID=1000
        if [ -d "$media" ] && [ "$(stat -c %u "$media")" != 0 ]; then PUID=$(stat -c %u "$media") PGID=$(stat -c %g "$media"); fi
    fi
fi

# -- Its files ---------------------------------------------------------------------------------------------------------
# The ones there are kept in .before until the new image is built: nothing that runs is touched until then.
files="app bin launcher linux src windows install.sh compose.yaml .env.example entrypoint.sh .dockerignore Dockerfile LICENSE"
before=$folder/.before
put_back() {
    trap '' HUP INT TERM
    for file in $files; do
        rm -rf "${folder:?}/$file"
        [ ! -e "$before/$file" ] || mv "$before/$file" "$folder/$file"
    done
    rm -rf "$before"
    if [ -n "$first" ]; then
        rm -f "$folder/.env" "$folder/build.log.new"
        rmdir "$folder" 2> /dev/null || true
    fi
}
mkdir -p "$folder" 2> /dev/null && [ -w "$folder" ] || fail "Couldn't install Relayarr. Can't write in $folder."
# One cut short (a power cut) left the ones before.
[ ! -d "$before" ] || put_back
changed=''
if [ -z "$first" ] && [ -f "$folder/linux/compose.yaml" ] && ! cmp -s "$folder/compose.yaml" "$folder/linux/compose.yaml"; then changed=1; fi
mkdir "$before"
trap put_back EXIT
trap 'exit 1' HUP INT TERM
for file in $files; do [ ! -e "$folder/$file" ] || mv "$folder/$file" "$before/$file"; done
for file in $files; do cp -R "$from/$file" "$folder/$file" || fail "Couldn't install Relayarr. Check that this computer has enough free space, then try again."; done
# A compose.yaml of their own making: kept in use where the release's hasn't changed since.
if [ -n "$changed" ] && cmp -s "$before/linux/compose.yaml" "$folder/linux/compose.yaml"; then
    cp "$before/compose.yaml" "$folder/compose.yaml"
    changed=''
fi
cd "$folder"

if [ -n "$first" ]; then
    # Looks for the apps already running, and writes .env. Starting it is below.
    RELAYARR_ENGINE=$engine RELAYARR_COMPOSE=$compose RELAYARR_ONLY_SETTINGS=1 MEDIA_DIR=$media PUID=$PUID PGID=$PGID ./install.sh
    set_env RELAYARR_ENGINE $kind
    if [ $kind = docker ]; then set_env RELAYARR_THIS_MACHINE host.docker.internal:host-gateway; else set_env RELAYARR_RESTART always; fi
fi
# Compose takes these from whoever runs this before .env: only a first install's count, and they're in .env now.
unset MEDIA_DIR PUID PGID
# A Couchdog on this computer, by each address it may give for itself: it pairs only at one Relayarr has been told, as
# what comes from this computer looks the same whoever sent it. Added to what's there, for an address that's new since.
told=$(setting RELAYARR_COUCHDOG_ADDRESSES)
for address in host.docker.internal $(hostname -I 2> /dev/null || ip -4 -o addr show scope global 2> /dev/null | awk '{sub("/.*", "", $4); print $4}'); do
    case $address in *:*) continue ;; esac
    case ",$told," in *",http://$address:8787,"*) ;; *) told=${told:+$told,}http://$address:8787 ;; esac
done
set_env RELAYARR_COUCHDOG_ADDRESSES "$told"
# podman-compose gives a setting .env doesn't name as the text in compose.yaml, ${...} and all. So they're named, blank,
# before the rest: the last one of a name counts, so theirs does.
if [ $kind = podman ]; then
    blank=$(sed -n 's/^ *[A-Z_]*: \${\([A-Z_]*\):-.*/\1/p' compose.yaml | sort -u | while read -r name; do
        grep -q "^$name=" .env || echo "$name="
    done)
    if [ -n "$blank" ]; then
        kept=$(mktemp)
        { echo "# Podman needs these named. Set any of them further down."; echo "$blank"; echo; cat .env; } > "$kept"
        cat "$kept" > .env
        rm -f "$kept"
    fi
fi

# -- Start it ----------------------------------------------------------------------------------------------------------
if [ -n "$first" ]; then echo "Setting up Relayarr. This takes a few minutes."; else echo "Updating Relayarr. This takes a few minutes."; fi
if ! $compose build > "$folder/build.log.new" 2>&1; then
    tail -n 15 "$folder/build.log.new" >&2
    kept=$(mktemp) && cp "$folder/build.log.new" "$kept" && rm -f "$folder/build.log.new"
    fail "Couldn't install Relayarr. Check this computer's connection and free space, then run this again. What happened is in $kept."
fi
# (podman-compose says it's up when it isn't.)
started() { [ -n "$($engine ps -a -q --filter label=com.docker.compose.project=relayarr 2> /dev/null)" ]; }
if ! $compose up -d >> "$folder/build.log.new" 2>&1 || ! started; then
    tail -n 15 "$folder/build.log.new" >&2
    # The image is built and its settings are written: running this again goes on from here.
    trap - EXIT HUP INT TERM
    rm -rf "$before"
    rm -f "$folder/build.log.new"
    fail "Couldn't start Relayarr. Run this again once that's put right."
fi
trap - EXIT HUP INT TERM
rm -f "$folder/build.log.new"
if [ -n "$changed" ]; then
    cp "$before/compose.yaml" "$folder/compose.yaml.before"
    echo "This update replaced compose.yaml, which you had changed. Yours is in compose.yaml.before."
    echo "Put your changes in compose.override.yaml instead, which updates never touch."
fi
rm -rf "$before"

# Where its page is, as .env publishes it: <port>:<port>, or with an address before.
published=$(setting RELAYARR_PUBLISH)
published=${published:-8789:8789}
port=${published%:*}
at=''
case $port in *:*) at=${port%:*} port=${port##*:} ;; esac
case $at in '' | 0.0.0.0) at='' ;; esac
page=http://${at:-localhost}:$port
waited=0
until curl -q -fsS --max-time 3 "$page/health" 2> /dev/null | grep '"app":"relayarr"' > /dev/null; do
    [ $waited -lt 180 ] || fail "Relayarr was started, but it isn't answering. To see why, run: cd '$folder' && $compose logs relayarr"
    sleep 1
    waited=$((waited + 1))
done

echo
echo "Relayarr is running."
echo
# Until its account is made, its page goes to where it is, with the code that takes.
code=''
case $(curl -q -s -o /dev/null -w '%{redirect_url}' --max-time 5 "$page/") in */welcome*) code=$(setting RELAYARR_SETUP_CODE) ;; esac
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
echo
echo "Your library folder:"
echo "  $(setting MEDIA_DIR)"
echo
echo "Relayarr's settings are in $folder/.env."
if [ $kind = podman ] && [ -n "$rootless" ] && ! { systemctl --user is-enabled podman-restart.service > /dev/null 2>&1 && [ -e "/var/lib/systemd/linger/$(id -un)" ]; }; then
    echo
    echo "To start Relayarr when this computer restarts, run:"
    echo "  systemctl --user enable podman-restart.service && loginctl enable-linger"
fi
