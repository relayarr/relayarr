#!/bin/bash
# Builds what installs Relayarr on Linux without a copy of this repository: relayarr-linux-<version>.tar.gz, from a built
# Relayarr (relayarr.jar and its bundle.info, as the release's build job makes them). It's what the image is built from,
# with that jar in place of the source and Gradle, and the compose file: install-linux.sh downloads it, checks it, and
# runs its linux/setup.sh.
#
#   ./gradlew bundle
#   linux/build-package.sh --version 0.1.400
#
# --built <dir>: a folder with relayarr.jar and bundle.info; by default they're taken from build/
# --out <dir>:   build/linux by default
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(dirname "$here")
version='' out="$root/build/linux" jar="$root/build/libs/relayarr.jar" info="$root/build/bundle-info/bundle.info"
while [ $# -gt 0 ]; do
    case $1 in
        --version) version=$2 ;;
        --built) jar="$2/relayarr.jar" info="$2/bundle.info" ;;
        --out) out=$2 ;;
        *) echo "Unknown option $1" >&2; exit 2 ;;
    esac
    shift 2
done
fail() { echo "$1" >&2; exit 1; }

[ -n "$version" ] || fail "Give a --version"
for file in "$jar" "$info"; do [ -f "$file" ] || fail "No $file (./gradlew bundle)"; done
[ "$(sed -n 's/^version=//p' "$info")" = "$version" ] || fail "$info is version $(sed -n 's/^version=//p' "$info"), not $version"

mkdir -p "$out"
out=$(cd "$out" && pwd)
stage="$out/relayarr"
rm -rf "$stage"
mkdir -p "$stage"/{app,bin,launcher,linux,src/main/resources,windows/licenses}
cp "$jar" "$info" "$stage/app/"
cd "$root"
cp install.sh entrypoint.sh .dockerignore LICENSE "$stage/"
cp bin/relayarr "$stage/bin/"
cp launcher/relaunch.sh launcher/update-key.pem "$stage/launcher/"
cp src/main/resources/apps.json "$stage/src/main/resources/"
cp windows/licenses/relaunch.txt "$stage/windows/licenses/"
cp linux/setup.sh "$stage/linux/"
echo .before >> "$stage/.dockerignore"

# The image without the stage that builds the jar: what runs it, and the release's own jar. RELAYARR_INSTALLED_BY has its
# page say how to do things as this install has them.
awk '
    /^FROM / { stages++ }
    stages == 1 { next }
    /^COPY --from=build / { print "COPY app/ /app/"; print "ENV RELAYARR_INSTALLED_BY=install-linux"; next }
    { print }
' Dockerfile > "$stage/Dockerfile"
[ "$(grep -c '^FROM ' "$stage/Dockerfile")" = 1 ] && grep -qx 'COPY app/ /app/' "$stage/Dockerfile" && ! grep -q 'gradlew\|--from' "$stage/Dockerfile" ||
    fail "The Dockerfile isn't as this expects: two stages, the first named build"

# The compose file, with what setup.sh sets in .env: this machine's name for a Couchdog on it (Docker needs telling), and
# when it's started again (Podman starts only "always" at boot). Where SELinux is on, a container may use only folders
# labelled for it: this one goes without, rather than have the whole library labelled again. And no default inside another,
# which podman-compose can't read: moving HTTPS takes RELAYARR_PUBLISH_HTTPS as well, as its .env.example says.
awk '
    /^    # extra_hosts:$/ { print "    extra_hosts:"; hosts = 1; next }
    hosts == 1 && /^    #   - "host.docker.internal:host-gateway"$/ { print "      - \"${RELAYARR_THIS_MACHINE:-relayarr.invalid:127.0.0.1}\""; hosts = 2; next }
    /^    restart: unless-stopped$/ { print "    restart: ${RELAYARR_RESTART:-unless-stopped}"; print "    security_opt:"; print "      - label=disable"; restart = 1; next }
    /on the same port unless RELAYARR_PUBLISH_HTTPS says otherwise: one setting names the port both sides\.$/ {
        print "      # on 8790 unless RELAYARR_PUBLISH_HTTPS says otherwise: another port is set in both."; next
    }
    index($0, nested) { at = index($0, nested); $0 = substr($0, 1, at - 1) "${RELAYARR_PUBLISH_HTTPS:-8790:8790}" substr($0, at + length(nested)); https++ }
    { print }
    END { exit !(hosts == 2 && restart && https == 2) }
' nested='${RELAYARR_PUBLISH_HTTPS:-${RELAYARR_HTTPS_PORT:-8790}:${RELAYARR_HTTPS_PORT:-8790}}' compose.yaml > "$stage/compose.yaml" ||
    fail "compose.yaml isn't as this expects: its extra_hosts commented out, restart: unless-stopped, and HTTPS's port twice"
! grep -q '\${[^}]*\${' "$stage/compose.yaml" || fail "compose.yaml has a default inside another, which podman-compose can't read"
awk '
    { print }
    /^# RELAYARR_HTTPS_PORT=8443$/ { print "# RELAYARR_PUBLISH_HTTPS=8443:8443"; https = 1 }
    END { exit !https }
' .env.example > "$stage/.env.example" || fail ".env.example isn't as this expects: RELAYARR_HTTPS_PORT=8443, commented out"
# As it came, to tell whether someone has changed theirs.
cp "$stage/compose.yaml" "$stage/linux/compose.yaml"
chmod 755 "$stage/install.sh" "$stage/linux/setup.sh" "$stage/entrypoint.sh" "$stage/bin/relayarr"

package="$out/relayarr-linux-$version.tar.gz"
tar --owner=0 --group=0 -czf "$package" -C "$out" relayarr
echo "$package ($(($(stat -c %s "$package") / 1000000)) MB)"
