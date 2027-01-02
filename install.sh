#!/bin/sh
# Relayarr's installer, for Linux with Docker or Podman. Run it in this folder (beside compose.yaml):
#
#   ./install.sh
#
# It only installs Relayarr: it downloads no apps. It looks for Sonarr, Radarr, Prowlarr and SABnzbd already running
# (in Docker or Podman containers, or installed on this machine at their usual ports and folders), reads each one's API
# key from its own config where it can, and records what it found in .env, so Relayarr's page offers "Use mine" for
# each. Then it starts Relayarr and prints the address to open: everything else happens in the browser.
#
# Options: --dry-run (say what it found and would write, change nothing); --only <prefix> (look only at containers
# whose names start with it).

# linux/setup.sh runs this for its settings alone, naming the engine in RELAYARR_ENGINE and RELAYARR_COMPOSE, with
# RELAYARR_ONLY_SETTINGS, MEDIA_DIR, PUID and PGID, and TV_DIR, DOWNLOADS_DIR, each one's _MOUNT and each folder there, as compose.yaml has them.
set -eu

dry_run=0
only=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) dry_run=1 ;;
    --only) shift; only="${1:-}" ;;
    -h|--help) sed -n '2,13p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "Unknown option: $1 (see --help)" >&2; exit 2 ;;
  esac
  shift
done

cd "$(dirname "$0")"
[ -f compose.yaml ] || { echo "Run this beside Relayarr's compose.yaml." >&2; exit 1; }

# -- The container engine ----------------------------------------------------------------------------------------------
if [ -n "${RELAYARR_ENGINE:-}" ]; then
  engine=$RELAYARR_ENGINE
  compose=${RELAYARR_COMPOSE:-$engine compose}
elif command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
  engine=docker
  if docker compose version >/dev/null 2>&1; then compose="docker compose"; else compose="docker-compose"; fi
elif command -v podman >/dev/null 2>&1; then
  engine=podman
  if command -v podman-compose >/dev/null 2>&1; then compose="podman-compose"; else compose="podman compose"; fi
else
  echo "Relayarr needs Docker or Podman. Install one, then run this again. https://docs.docker.com/engine/install/" >&2
  exit 1
fi

if [ "$dry_run" = 0 ] && ! $compose version >/dev/null 2>&1; then
  echo "Relayarr needs Docker Compose or podman-compose. Install one, then run this again." >&2
  exit 1
fi

# This machine's address on its network, as the other machines (and Relayarr's container) reach it.
host_ip=$(hostname -I 2>/dev/null | awk '{print $1}')
[ -n "$host_ip" ] || host_ip=$(ip route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i <= NF; i++) if ($i == "src") print $(i + 1)}')
[ -n "$host_ip" ] || host_ip=localhost

# -- What's already running ------------------------------------------------------------------------------------------
# An app's port, the file its key is in (in its container's /config), and how the key is written there.
app_port() { case "$1" in sonarr) echo 8989 ;; radarr) echo 7878 ;; prowlarr) echo 9696 ;; sabnzbd) echo 8080 ;; esac; }
key_file() { if [ "$1" = sabnzbd ]; then echo sabnzbd.ini; else echo config.xml; fi; }
key_from() {
  if [ "$1" = sabnzbd ]; then sed -n 's/^api_key *= *\([0-9a-zA-Z]*\).*/\1/p' | head -n 1
  else sed -n 's:.*<ApiKey>\([^<]*\)</ApiKey>.*:\1:p' | head -n 1; fi
}

found_url=""; found_key=""; found_how=""
find_container() {
  app=$1; port=$(app_port "$app")
  for name in $($engine ps --format '{{.Names}}' 2>/dev/null); do
    case "$name" in "$only"*) ;; *) continue ;; esac
    image=$($engine inspect --format '{{.Config.Image}}' "$name" 2>/dev/null || true)
    case "$image" in *relayarr*) continue ;; esac
    case "$image" in *"$app"*) ;; *) continue ;; esac
    published=$($engine port "$name" "$port/tcp" 2>/dev/null | head -n 1 | sed 's/.*://')
    if [ -n "$published" ]; then found_url="http://$host_ip:$published"; else found_url="http://$name:$port"; fi
    # Read inside its container: its config folder may belong to another user out here.
    found_key=$($engine exec "$name" cat "/config/$(key_file "$app")" 2>/dev/null | key_from "$app" || true)
    # Or given to it in its environment, which wins over its config (SONARR__AUTH__APIKEY).
    if [ -z "$found_key" ] && [ "$app" != sabnzbd ]; then
      upper=$(echo "$app" | tr '[:lower:]' '[:upper:]')
      found_key=$($engine inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$name" 2>/dev/null | sed -n "s/^${upper}__AUTH__APIKEY=//p" | head -n 1)
    fi
    found_how="${engine#sudo } container $name"
    [ -z "$published" ] && found_how="$found_how (not published: put Relayarr on its network)"
    return 0
  done
  return 1
}

find_native() {
  app=$1; port=$(app_port "$app")
  # Only one that answers as itself (in a header, where it asks for Basic sign-in): another program may have its usual port.
  curl -sSLi --noproxy '*' --max-time 3 "http://127.0.0.1:$port/" 2>/dev/null | grep -i "$app" >/dev/null || return 1
  found_url="http://$host_ip:$port"; found_key=""; found_how="installed on this machine"
  title=$(echo "$app" | sed 's/^./\U&/')
  for dir in "/var/lib/$app" "$HOME/.config/$title" "/var/lib/$title" "$HOME/.$app" "/opt/$app"; do
    file="$dir/$(key_file "$app")"
    if [ -r "$file" ]; then found_key=$(key_from "$app" < "$file"); break; fi
  done
  return 0
}

updates=""
any_found=0
note() { updates="$updates$1=$2
"; }
for app in sonarr radarr prowlarr sabnzbd; do
  upper=$(echo "$app" | tr '[:lower:]' '[:upper:]')
  found_url=""; found_key=""; found_how=""
  if find_container "$app" || { [ -z "$only" ] && find_native "$app"; }; then
    case "$app" in sabnzbd) title=SABnzbd ;; *) title=$(echo "$app" | sed 's/^./\U&/') ;; esac
    echo "Found $title on this computer. Relayarr will offer to use it."
    case "$found_how" in *"not published"*) echo "Relayarr can't reach it yet. Put $title and Relayarr on the same container network." ;; esac
    any_found=1
    note "${upper}_URL" "$found_url"
    note "${upper}_API_KEY" "$found_key"
    note "${upper}_FOUND" "$found_how"
  else
    note "${upper}_URL" ""
    note "${upper}_API_KEY" ""
    note "${upper}_FOUND" ""
  fi
done
# Which apps Relayarr runs is chosen on its page: nothing is downloaded before.
note RELAYARR_RUN ""

# The one-time setup code making Relayarr's account needs, so no one else on the network can take it first: printed
# below in the link to open, kept in .env until then (Relayarr ignores it once the account exists).
setup_code=$(sed -n 's/^RELAYARR_SETUP_CODE=\(.*\)/\1/p' .env 2>/dev/null | tail -n 1)
if [ -z "$setup_code" ]; then
  setup_code=$(LC_ALL=C tr -dc 'ABCDEFGHJKMNPQRSTUVWXYZ23456789' < /dev/urandom 2>/dev/null | head -c 12 | sed 's/\(....\)\(....\)\(....\)/\1-\2-\3/')
  note RELAYARR_SETUP_CODE "$setup_code"
fi

# -- .env ------------------------------------------------------------------------------------------------------------
if [ ! -f .env ]; then
  [ "$dry_run" = 1 ] || { cp .env.example .env && chmod 600 .env; }
  media="${MEDIA_DIR:-}"
  # Couchdog, when it's on this machine, plays from the folders it finds at the top of /srv, /mnt and /media (a library
  # at /srv/media has tv and movies one level down, which it finds by itself): so one that's already there is offered
  # first, else /srv/media.
  suggested=/srv/media
  for candidate in /srv/media /mnt/media /media/media; do
    if [ -d "$candidate" ]; then suggested=$candidate; break; fi
  done
  if [ -z "$media" ] && [ -t 0 ]; then
    printf 'Which folder should your movies and shows go in? [%s]: ' "$suggested"
    read -r media
  fi
  media="${media:-$suggested}"
  note MEDIA_DIR "$media"
  if [ -n "${RELAYARR_ONLY_SETTINGS:-}" ]; then
    note PUID "$PUID"
    note PGID "$PGID"
    for name in MEDIA_MOUNT TV_DIR TV_MOUNT DOWNLOADS_DIR DOWNLOADS_MOUNT RELAYARR_MOVIES_FOLDER RELAYARR_TV_FOLDER RELAYARR_DOWNLOADS_FOLDER; do
      eval "value=\${$name:-}"
      [ -z "$value" ] || note "$name" "$value"
    done
  else
    note PUID "$(id -u)"
    note PGID "$(id -g)"
    # On a drive a desktop adds (not one in /etc/fstab), Docker makes an empty folder in its place when it starts without it.
    drive=$(printf '%s/' "$media" | sed -En 's#^((/run)?/media/[^/]+/[^/]+)/.*#\1#p')
    in_fstab() { findmnt --fstab -no TARGET --mountpoint "$1" > /dev/null 2>&1; }
    if [ -n "$drive" ] && ! in_fstab "$drive" && ! in_fstab "${drive%/*}"; then
      note RELAYARR_STARTS_AGAIN false
      echo "That folder is on a drive this computer adds when it's connected. If the drive is ever disconnected, connect it, then restart Relayarr. README.md has a way around that, under \"When a drive is missing\"."
    fi
  fi
fi

# The apps Relayarr runs itself, in its own container, see the library as /data (compose.yaml mounts MEDIA_DIR there),
# while a Couchdog on this machine sees it where it is: so Relayarr is told that, for the folders it names to Couchdog.
# Written here, not asked for, and only where it's known to be right: no app of someone else's was found (theirs may
# mount another folder at /data, or none), and Couchdog isn't in a container of its own (it would see the library
# elsewhere again). A mapping set by hand is never overwritten; one written here (marked by the comment line above it)
# is replaced, or removed once it no longer applies.
paths_mark="# Written by install.sh (delete this line to keep the next one as it is):"
# The one just chosen, on a first install: .env still has the example's.
library=${media:-}
[ -n "$library" ] || library=$(sed -n 's/^MEDIA_DIR=//p' .env 2>/dev/null | tail -n 1)
library=$(printf '%s' "$library" | sed -e 's/^"\(.*\)"$/\1/' -e "s/^'\(.*\)'\$/\1/")
library=${library%/}
by_hand=$(sed -n 's/^RELAYARR_PATHS=//p' .env 2>/dev/null | tail -n 1)
ours=0
if [ -n "$by_hand" ] && [ "$(grep -F -x -B1 "RELAYARR_PATHS=$by_hand" .env | head -n 1)" = "$paths_mark" ]; then ours=1; fi
couchdog_container=0
for name in $($engine ps --format '{{.Names}}' 2>/dev/null); do
  case "$($engine inspect --format '{{.Config.Image}}' "$name" 2>/dev/null || true)" in *couchdog*) couchdog_container=1 ;; esac
done
want_paths=""
if [ "$any_found" = 0 ] && [ "$couchdog_container" = 0 ]; then
  case "$library" in
    /data) ;;
    /?*)
      want_paths="/data=$library"
      # What's on another drive.
      for mount in tv:TV_DIR downloads:DOWNLOADS_DIR; do
        eval "on=\${${mount#*:}:-}"
        [ -n "$on" ] || on=$(sed -n "s/^${mount#*:}=//p" .env 2>/dev/null | tail -n 1)
        case $on in
          *,*) want_paths="" library=$on; break ;;
          /?*) want_paths="$want_paths,/${mount%:*}=$on" ;;
        esac
      done
      case $library in *,*) want_paths=""; echo "Couchdog may not find your library, because its folder's name has a comma. Add the folder in Couchdog, under Plays from." ;; esac
      ;;
  esac
fi
drop_paths=0
if [ -n "$want_paths" ]; then
  if [ -z "$by_hand" ] || [ "$ours" = 1 ]; then note RELAYARR_PATHS "$want_paths"; fi
elif [ "$ours" = 1 ]; then
  drop_paths=1
fi

set_env() {
  # KEY=value in .env: replaced where it's set (or commented out), added where it isn't.
  key=$1; value=$2
  if grep -q "^#\{0,1\} *$key=" .env; then
    tmp=$(mktemp)
    awk -v k="$key" -v v="$value" 'BEGIN { done = 0 } $0 ~ "^#? *" k "=" { if (!done) { print k "=" v; done = 1 }; next } { print }' .env > "$tmp"
    cat "$tmp" > .env && rm -f "$tmp"
  else
    printf '%s=%s\n' "$key" "$value" >> .env
  fi
}

if [ "$dry_run" = 1 ]; then
  echo
  echo "Would write to .env:"
  printf '%s' "$updates" | sed 's/\(_API_KEY=\)\(....\).*/\1\2…/'
  exit 0
fi
# It holds the keys read from your apps, and your provider's password if given here: readable by you alone.
chmod 600 .env
# An older .env published HTTPS alone as RELAYARR_PUBLISH: that's now RELAYARR_PUBLISH_HTTPS, and RELAYARR_PUBLISH is
# the page's plain HTTP (else compose publishes the same port twice and won't start).
old_publish=$(sed -n 's/^RELAYARR_PUBLISH=//p' .env | tail -n 1)
old_https=$(sed -n 's/^RELAYARR_HTTPS_PORT=\([0-9][0-9]*\)$/\1/p' .env | tail -n 1)
if [ -n "$old_publish" ] && [ "${old_publish##*:}" = "${old_https:-8790}" ]; then
  echo "Moving RELAYARR_PUBLISH=$old_publish to RELAYARR_PUBLISH_HTTPS: RELAYARR_PUBLISH is now the page's plain HTTP (8789)."
  updates="${updates}RELAYARR_PUBLISH_HTTPS=$old_publish
RELAYARR_PUBLISH=8789:8789
"
fi
printf '%s' "$updates" | while IFS= read -r line; do
  [ -n "$line" ] && set_env "${line%%=*}" "${line#*=}"
done
# The mapping written here is marked, so a later run knows it may replace or remove it (a hand-made one is never touched).
if [ "$drop_paths" = 1 ] || { [ -n "$want_paths" ] && { [ -z "$by_hand" ] || [ "$ours" = 1 ]; }; }; then
  if [ "$drop_paths" = 1 ]; then mode=drop; else mode=mark; fi
  tmp=$(mktemp)
  awk -v m="$paths_mark" -v mode="$mode" '/^RELAYARR_PATHS=/ { if (mode == "mark") { print m; print }; next } $0 == m { next } { print }' .env > "$tmp"
  cat "$tmp" > .env && rm -f "$tmp"
fi
# HTTPS turned off as RELAYARR_HTTPS_PORT=off: compose would publish it as "off:off" and not start. Off is RELAYARR_HTTPS.
old_off=$(grep -iE '^RELAYARR_HTTPS_PORT=(off|false|no|none|0)$' .env | tail -n 1 | cut -d= -f2)
if [ -n "$old_off" ]; then
  echo "Changing RELAYARR_HTTPS_PORT=$old_off to RELAYARR_HTTPS=off: RELAYARR_HTTPS_PORT is only ever a port number."
  tmp=$(mktemp)
  grep -viE '^RELAYARR_HTTPS_PORT=(off|false|no|none|0)$' .env > "$tmp"
  cat "$tmp" > .env && rm -f "$tmp"
  set_env RELAYARR_HTTPS off
fi

[ -z "${RELAYARR_ONLY_SETTINGS:-}" ] || exit 0

# -- Start it ----------------------------------------------------------------------------------------------------------
# The image is built from this folder, as the release with the same commits: its version code is the count of them (as
# the release workflow counts main's), so a version Relayarr updated itself to never outranks a newer image built here.
# Run again after `git pull`, this builds the newer image.
RELAYARR_CODE=$(git rev-list --count HEAD 2>/dev/null || true)
if [ "$(git rev-parse --is-shallow-repository 2>/dev/null)" = true ]; then
  echo "This is a shallow clone, so its version can't be counted: the image is built as code 0, and runs only until Relayarr has updated itself." >&2
  RELAYARR_CODE=
fi
export RELAYARR_CODE
$compose up -d --build
port=$(sed -n 's/^RELAYARR_PUBLISH=\([0-9]*\):.*/\1/p' .env | tail -n 1)
echo
echo "Relayarr is running. To finish setting it up, open:"
echo "  http://$host_ip:${port:-8789}/welcome?code=$setup_code"
if grep -qiE '^RELAYARR_HTTPS(_PORT)?=(off|false|no|none|0)$' .env; then
  echo "Only a Couchdog on this computer can connect. HTTPS is off."
fi
