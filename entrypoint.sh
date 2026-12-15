#!/bin/sh
# Relayarr's container starts as root only to give its data folder (/relayarr) to PUID:PGID, then runs as them, as
# LinuxServer.io's images do: nothing else runs as root. Started as another user already (`user:`), it runs as that.
# What runs as them is the launcher (app-launcher), which runs the newest good version of Relayarr it has (the image's,
# or one Relayarr updated itself to) and lets Relayarr update itself. With arguments, the image's own Relayarr runs them.
set -e
PUID=${PUID:-1000}
PGID=${PGID:-1000}
export HOME=/relayarr
if [ "$#" -gt 0 ]; then
  set -- java -jar /app/relayarr.jar "$@"
else
  set -- sh /usr/local/bin/app-launcher
fi
if [ "$(id -u)" = 0 ]; then
  if [ "$(stat -c %u:%g /relayarr)" != "$PUID:$PGID" ]; then
    if ! chown -R "$PUID:$PGID" /relayarr; then
      echo "Relayarr couldn't give its data folder /relayarr to $PUID:$PGID (PUID and PGID). Give it to them yourself, or set PUID and PGID to its owner ($(stat -c %u:%g /relayarr))." >&2
      exit 1
    fi
  fi
  # The media folder: given to them only when it's empty (a fresh volume or folder), never a library already there.
  if [ -d /data ] && [ "$(stat -c %u:%g /data)" != "$PUID:$PGID" ] && [ -z "$(ls -A /data)" ]; then
    chown "$PUID:$PGID" /data || true
  fi
  exec setpriv --reuid="$PUID" --regid="$PGID" --clear-groups "$@"
fi
exec "$@"
