#!/bin/sh
# Installs Relayarr in ~/relayarr, or updates the one there, from the unpacked package this is in (linux/build-package.sh;
# install-linux.sh downloads and checks it, then runs this). Safe to run again: .env, compose.override.yaml and the data,
# which is in the container's own volume, stay as they are. A first install asks which folder the library is in, and
# install.sh looks for the apps already running.
#
#   setup.sh                  install, or update
#   setup.sh link             the address of Relayarr's page, with the setup code until its account is made
#   setup.sh reset-password   a new password for Relayarr's page
#   setup.sh uninstall        remove Relayarr's container, keeping its data and settings
#
# MEDIA_DIR, in its environment, is a first install's library folder, and then it isn't asked for.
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
    if [ -n "$snap" ]; then
        case $whole/ in "$HOME"/* | "$(cd "$HOME" && pwd -P)"/*) ;; *) echo "This computer's Docker, a snap, can only use folders in your home folder. Choose one there, such as $HOME/Media."; return ;; esac
    fi
    if ! ready_media; then echo "Can't make or write in $media. Choose another folder, such as $HOME/Media."; fi
}
# Whether $media is there or can be. With root, Docker makes one that isn't there.
ready_media() {
    [ -z "$rootless" ] || { mkdir -p "$media" 2> /dev/null && [ -w "$media" ]; }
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
    RELAYARR_ENGINE=$engine RELAYARR_COMPOSE=$compose RELAYARR_ONLY_SETTINGS=1 MEDIA_DIR=$media PUID=$PUID PGID=$PGID "$new/install.sh"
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
unset MEDIA_DIR PUID PGID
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
echo "Your library folder:"
echo "  $(setting MEDIA_DIR)"
echo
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
