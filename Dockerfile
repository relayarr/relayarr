# Relayarr: its adapter, built from this repository's source, and what the apps it runs itself need to run: Sonarr,
# Radarr and Prowlarr are self-contained .NET builds (needing ICU and SQLite), SABnzbd runs on Python with its own
# requirements. The apps themselves aren't in the image: Relayarr fetches upstream's own builds when it's to run them
# (src/main/resources/apps.json). The base images are pinned by digest (eclipse-temurin 21 on Ubuntu 26.04, as of 2026-12-11).
FROM docker.io/library/eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
# build.gradle.kts reads the Windows and Mac runtimes' numbers from here, for each bundle's bundle.info.
COPY windows/relayarr.xml windows/
COPY mac/io.github.relayarr.relayarr.plist mac/
RUN ./gradlew --no-daemon --quiet help
COPY src src
# A release's version code (the release workflow's); built without one, it's code 0, which any release is newer than.
ARG RELAYARR_CODE=
RUN ./gradlew --no-daemon --quiet bundleDir -x test ${RELAYARR_CODE:+-Prelayarr.code=$RELAYARR_CODE}

FROM docker.io/library/eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-venv libicu78 libsqlite3-0 par2 7zip tar ca-certificates tini curl openssl \
 && rm -rf /var/lib/apt/lists/*
# SABnzbd's own requirements, for the version Relayarr pins (apps.json), from its own source (checked by its sha256),
# into a Python environment of its own.
COPY src/main/resources/apps.json /tmp/apps.json
RUN python3 - <<'PY'
import hashlib, io, json, tarfile, urllib.request
sab = json.load(open("/tmp/apps.json"))["sabnzbd"]
build = sab["builds"]["any"]
data = urllib.request.urlopen(build["urls"][0]).read()
assert len(data) == build["size"] and hashlib.sha256(data).hexdigest() == build["sha256"], "SABnzbd's source isn't the build named"
folder = sab["run"].split("/")[0]
with tarfile.open(fileobj=io.BytesIO(data)) as archive:
    open("/tmp/sabnzbd-requirements.txt", "wb").write(archive.extractfile(folder + "/requirements.txt").read())
PY
RUN python3 -m venv /opt/sabnzbd \
 && /opt/sabnzbd/bin/pip install --no-cache-dir -r /tmp/sabnzbd-requirements.txt \
 && rm /tmp/apps.json /tmp/sabnzbd-requirements.txt
# The version it's installed with: an app bundle (bundle.info and relayarr.jar), run by the launcher, which runs a newer
# one Relayarr updated itself to instead, checked with the key beside it (launcher/relaunch.sh: relaunch's, pinned to
# its release, https://github.com/couchdog-tv/relaunch).
COPY --from=build /src/build/bundle/ /app/
COPY --chmod=755 launcher/relaunch.sh /usr/local/bin/relaunch
COPY windows/licenses/relaunch.txt /usr/share/doc/relaunch/LICENSE
COPY launcher/update-key.pem /etc/relayarr/update-key.pem
COPY --chmod=755 entrypoint.sh /usr/local/bin/relayarr-entrypoint
# `relayarr reset-password` and the rest, run with exec: as PUID:PGID, never root.
COPY --chmod=755 bin/relayarr /usr/local/bin/relayarr
# Its state (the events tokens, its certificate's key, the apps it runs) belongs to PUID:PGID, never root: the
# entrypoint gives /relayarr to them and runs Relayarr as them. The library is /data, as the apps see it.
RUN mkdir /relayarr /data && chown 1000:1000 /relayarr
ENV RELAYARR_DATA=/relayarr RELAYARR_PYTHON=/opt/sabnzbd/bin/python
# The launcher's settings: the versions Relayarr updated itself to are kept in its data, and the one that runs is
# unpacked afresh at each start into /tmp. Healthy once its handshake answers. LAUNCHER_RUNTIME is this image's number:
# raised with what a release's bundle needs of the image (its minRuntime, build.gradle.kts).
ENV LAUNCHER_APP=relayarr LAUNCHER_HOME=/relayarr/launcher LAUNCHER_RUN=/tmp/relayarr-run LAUNCHER_BUNDLED=/app \
    LAUNCHER_RUNTIME=1 LAUNCHER_PUBLIC_KEY=/etc/relayarr/update-key.pem LAUNCHER_COMMAND="java -jar relayarr.jar" \
    LAUNCHER_HEALTH_CHECK="curl -fsS -o /dev/null --max-time 5 http://\${RELAYARR_HOST:-127.0.0.1}:\${RELAYARR_PORT:-8789}/couchdog/source"
VOLUME /relayarr
EXPOSE 8789 8790 8791-8798
# tini is PID 1: it reaps what the apps' own children (par2, unrar, ffprobe) leave behind when one of them ends, and
# passes the stop on to the launcher, which passes it on to Relayarr, which stops the apps.
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/relayarr-entrypoint"]
