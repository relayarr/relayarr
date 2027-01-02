#!/bin/sh
# Relayarr's container starts as root only to give its data folder (/relayarr) to PUID:PGID, then runs as them, as
# LinuxServer.io's images do: nothing else runs as root. Started as another user already (`user:`), it runs as that.
# What runs as them is the launcher (relaunch), which runs the newest good version of Relayarr it has (the image's,
# or one Relayarr updated itself to) and lets Relayarr update itself. With arguments, the image's own Relayarr runs them.
set -e
PUID=${PUID:-1000}
PGID=${PGID:-1000}
export HOME=/relayarr
if [ "$#" -gt 0 ]; then
  set -- java -jar /app/relayarr.jar "$@"
else
  set -- sh /usr/local/bin/relaunch
fi
if [ "$(id -u)" = 0 ]; then
  if [ "$(stat -c %u:%g /relayarr)" != "$PUID:$PGID" ]; then
    if ! chown -R "$PUID:$PGID" /relayarr; then
      echo "Relayarr couldn't give its data folder /relayarr to $PUID:$PGID (PUID and PGID). Give it to them yourself, or set PUID and PGID to its owner ($(stat -c %u:%g /relayarr))." >&2
      exit 1
    fi
  fi
  # The media folder: given to them only when it's empty (a fresh volume or folder), never a library already there. Nor
  # where its folders are named: it may then be the computer's own folder for drives, empty while none is connected.
  if [ -z "$RELAYARR_MOVIES_FOLDER" ] && [ -d /data ] && [ "$(stat -c %u:%g /data)" != "$PUID:$PGID" ] && [ -z "$(ls -A /data)" ]; then
    chown "$PUID:$PGID" /data || true
  fi
  # Each folder movies, shows and downloads go in, and the ones deleted files are kept in beside them: made for them
  # once, as a whole drive is often root's. One made before (folders-made) that isn't there has its drive away.
  for folder in "$RELAYARR_MOVIES_FOLDER" "$RELAYARR_TV_FOLDER" "$RELAYARR_DOWNLOADS_FOLDER"; do
    { [ -n "$folder" ] && ! grep -qxF "$folder" /relayarr/folders-made 2> /dev/null; } || continue
    for each in "$folder" "${folder%/*}/Relayarr deleted files"; do
      if [ ! -e "$each" ] && mkdir -p "$each"; then chown "$PUID:$PGID" "$each" || true; fi
    done
    [ ! -d "$folder" ] || echo "$folder" >> /relayarr/folders-made
  done
  # A folder of apps shared with other Relayarrs (RELAYARR_APPS_DIR): likewise, only when it's empty.
  if [ -n "$RELAYARR_APPS_DIR" ] && [ -d "$RELAYARR_APPS_DIR" ] && [ "$(stat -c %u:%g "$RELAYARR_APPS_DIR")" != "$PUID:$PGID" ] && [ -z "$(ls -A "$RELAYARR_APPS_DIR")" ]; then
    chown "$PUID:$PGID" "$RELAYARR_APPS_DIR" || true
  fi
  exec setpriv --reuid="$PUID" --regid="$PGID" --clear-groups "$@"
fi
exec "$@"
