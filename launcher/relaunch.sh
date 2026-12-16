#!/bin/sh
# relaunch 1.0.0 (https://github.com/couchdog-tv/relaunch, MIT): runs the newest good version of an app, and lets the
# app update itself. Its contract with the app (LAUNCHER_VERSION, below) is 1.
#
# Nothing in it is any one app's: the app is named by its settings, below, and any app that follows the README can be
# run by it, in a container (as its entrypoint, behind an init such as tini) or under systemd. Take it from a release,
# checked against the release's SHA256SUMS, and keep it unchanged: its second line says which release it is.
#
# What runs is only ever what a signed bundle holds (or what it was installed with): each version is kept as its signed
# bundle, and at every start the one to run is copied off the data folder once, its signature checked on that copy, and
# that copy unpacked into $LAUNCHER_RUN, which is rebuilt each start and never kept. So nothing written into the data
# folder, by anyone, runs unless the key signed it.
#
# What it does, each time the app stops and when it starts:
#   1. A bundle the app staged ($LAUNCHER_HOME/staged/bundle.tar.gz and bundle.sig, the folder renamed into place
#      whole) is checked as above, and against its bundle.info (this app's, a runtime it has), and kept, the copy it
#      checked, as $LAUNCHER_HOME/versions/<code>/ (bundle.tar.gz, bundle.sig), renamed into place whole. Anything
#      else is refused and said.
#   2. The newest version it has runs: the highest code among the kept versions whose signature and bundle.info check
#      out (one that doesn't is said and removed), and the one it was installed with ($LAUNCHER_BUNDLED). A version that
#      hasn't been healthy here yet is on trial: until $LAUNCHER_HEALTH_CHECK passes, within $LAUNCHER_HEALTH_TIMEOUT
#      seconds of its start, it hasn't proved itself; one that stops before or isn't healthy in time is stopped,
#      removed, and the one before it runs instead (going back). One that passes is marked good, and kept with the good
#      one before it; older ones go.
#   3. What came of a bundle (installed, gone back from, refused) is written to $LAUNCHER_HOME/outcome, for the app to
#      read and tell (result=, version=, from=, reason=, at=).
#   4. When the app stops with a bundle staged (whatever its exit code, a crash too), it goes back to 1. When it stops
#      otherwise, the launcher stops too, with the app's exit code, so the container's restart policy or systemd's
#      Restart= starts it again. A stop it's sent is passed on to the app, or, before the app runs, ends it at once.
#
# Settings (environment):
#   LAUNCHER_APP           the app's name, as its bundles' bundle.info says it (name=)
#   LAUNCHER_HOME          a folder it may write, kept across restarts (in the app's data volume): versions/, staged/
#   LAUNCHER_RUN           where the version that runs is unpacked, rebuilt each start (default: a folder in $TMPDIR)
#   LAUNCHER_BUNDLED       the folder of the version it was installed with (the image's), with its own bundle.info
#   LAUNCHER_COMMAND       how to start a version, run by sh in that version's folder (exec'd, so it gets signals)
#   LAUNCHER_HEALTH_CHECK  a command, run by sh in the version's folder with the app's environment, that succeeds once
#                          the app is healthy; it must end by itself (curl --max-time 5 of its health route, say)
#   LAUNCHER_HEALTH_TIMEOUT  seconds a version on trial has to become healthy, from its start (default 180)
#   LAUNCHER_PUBLIC_KEY    the PEM file of the RSA key its bundles are signed with (PKCS #1 v1.5 over SHA-256)
#   LAUNCHER_RUNTIME       this runtime's number: a bundle whose minRuntime is above it is never run here (default 0)
#   LAUNCHER_RELEASES      the app's update list, passed on to the app; the launcher itself never reads it
# The app gets them all, and LAUNCHER_VERSION (the contract's number), LAUNCHER_APP_DIR and LAUNCHER_APP_CODE (what
# runs), and LAUNCHER_ON_TRIAL (true while it hasn't been healthy here yet: an app makes no change it can't undo until
# healthy). Once it's healthy, the launcher writes $LAUNCHER_HOME/versions/$LAUNCHER_APP_CODE/.good, which an app on
# trial may watch for to know its trial is over: that name and place are part of the contract (README.md).
#
# Needs: a POSIX sh, openssl, tar and gzip, sed, grep, head, sort, cp, date. Its own line endings must be LF.
set -u

RELAUNCH_RELEASE=1.0.0
LAUNCHER_VERSION=1
: "${LAUNCHER_APP:?relaunch: LAUNCHER_APP isn't set}"
: "${LAUNCHER_HOME:?relaunch: LAUNCHER_HOME isn't set}"
: "${LAUNCHER_BUNDLED:?relaunch: LAUNCHER_BUNDLED isn't set}"
: "${LAUNCHER_COMMAND:?relaunch: LAUNCHER_COMMAND isn't set}"
: "${LAUNCHER_HEALTH_CHECK:?relaunch: LAUNCHER_HEALTH_CHECK isn't set}"
: "${LAUNCHER_PUBLIC_KEY:?relaunch: LAUNCHER_PUBLIC_KEY isn't set}"
LAUNCHER_RUN=${LAUNCHER_RUN:-${TMPDIR:-/tmp}/relaunch-$LAUNCHER_APP}
LAUNCHER_HEALTH_TIMEOUT=${LAUNCHER_HEALTH_TIMEOUT:-180}
LAUNCHER_RUNTIME=${LAUNCHER_RUNTIME:-0}
LAUNCHER_RELEASES=${LAUNCHER_RELEASES:-}
export LAUNCHER_VERSION LAUNCHER_APP LAUNCHER_HOME LAUNCHER_RUN LAUNCHER_BUNDLED LAUNCHER_COMMAND LAUNCHER_HEALTH_CHECK \
    LAUNCHER_HEALTH_TIMEOUT LAUNCHER_PUBLIC_KEY LAUNCHER_RUNTIME LAUNCHER_RELEASES

versions=$LAUNCHER_HOME/versions
staged=$LAUNCHER_HOME/staged
work=$LAUNCHER_RUN/work
current=$LAUNCHER_RUN/current
child=
stopping=false
status=143

say() { echo "relaunch: $*" >&2; }

# info DIR KEY: KEY's value in DIR's bundle.info, or nothing.
info() { [ -f "$1/bundle.info" ] && sed -n "s/^$2=//p" "$1/bundle.info" | head -n 1; }

number() { case $1 in '' | *[!0-9]*) return 1 ;; esac; }

# record RESULT VERSION FROM REASON: what came of a bundle, replaced whole.
record() {
    mkdir -p "$LAUNCHER_HOME" 2>/dev/null || return 0
    printf 'result=%s\nversion=%s\nfrom=%s\nreason=%s\nat=%s\n' "$1" "$2" "$3" "$4" "$(date +%s)" > "$LAUNCHER_HOME/outcome.tmp" &&
        mv -f "$LAUNCHER_HOME/outcome.tmp" "$LAUNCHER_HOME/outcome"
    say "$1 $2${4:+: $4}"
}

# A stop that came while the app wasn't running: nothing to pass it on to, so the launcher ends here.
stop_if_asked() { if $stopping; then say "stopped before $LAUNCHER_APP started"; exit "$status"; fi; }

# check SRC [CODE]: SRC's bundle.tar.gz and bundle.sig, copied off the data folder once into $work, the copy's signature
# checked, and the copy unpacked into $work/app; then its bundle.info: this app's, with a code (CODE, when given), for a
# runtime it has. True when it all checks out; else $why says what didn't, and $not_now is true when it's this machine's
# fault (the key unreadable, no room to unpack), not the bundle's: then a kept version is left as it is.
check() {
    why=
    newer_runtime=false
    not_now=false
    rm -rf "$work"
    if ! mkdir -p "$work/app"; then why="it can't be unpacked in $LAUNCHER_RUN"; not_now=true; return 1; fi
    if [ ! -f "$1/bundle.tar.gz" ] || [ ! -f "$1/bundle.sig" ]; then why="it has no bundle.tar.gz and bundle.sig"; return 1; fi
    # A key that can't be read (a wrong path, its permissions) would fail every signature: nothing kept is removed for it.
    if ! openssl pkey -pubin -in "$LAUNCHER_PUBLIC_KEY" -noout >/dev/null 2>&1; then
        why="the key it's checked with can't be read"
        not_now=true
        return 1
    fi
    if [ ! -r "$1/bundle.tar.gz" ] || [ ! -r "$1/bundle.sig" ]; then why="it can't be read"; return 1; fi
    # Readable, so a copy that fails is this machine's (a full disk, a small tmpfs), not the bundle's.
    if ! cp "$1/bundle.tar.gz" "$work/bundle.tar.gz" || ! cp "$1/bundle.sig" "$work/bundle.sig"; then
        why="it can't be copied into $LAUNCHER_RUN"
        not_now=true
        return 1
    fi
    if ! openssl base64 -d -A -in "$work/bundle.sig" -out "$work/bundle.sig.bin" 2>/dev/null ||
        ! openssl dgst -sha256 -verify "$LAUNCHER_PUBLIC_KEY" -signature "$work/bundle.sig.bin" "$work/bundle.tar.gz" >/dev/null 2>&1; then
        why="its signature isn't from the key this launcher trusts"
        return 1
    fi
    # Signed, so a bundle that fails to unpack is far likelier this machine's fault (no room) than the bundle's.
    if ! tar -xzof "$work/bundle.tar.gz" -C "$work/app"; then why="it can't be unpacked in $LAUNCHER_RUN"; not_now=true; return 1; fi
    its=$(info "$work/app" code)
    min=$(info "$work/app" minRuntime)
    if [ "$(info "$work/app" name)" != "$LAUNCHER_APP" ]; then why="it's a bundle of $(info "$work/app" name), not $LAUNCHER_APP"
    elif ! number "$its"; then why="its bundle.info has no code"
    elif [ -n "${2:-}" ] && [ "$its" != "$2" ]; then why="it's version code $its, kept as $2"
    elif ! number "$min"; then why="its bundle.info doesn't say which runtime it needs (minRuntime)"
    elif [ "$min" -gt "$LAUNCHER_RUNTIME" ]; then why="it needs runtime $min, and this one is $LAUNCHER_RUNTIME"; newer_runtime=true
    fi
    [ -z "$why" ]
}

# What the app was running (its version), for outcome's from=.
current_name=

# Whatever a stop or a power cut left half done: downloads and stagings of the app's, and the launcher's own take-ins.
tidy() { rm -rf "$LAUNCHER_HOME"/.download.* "$LAUNCHER_HOME"/.staging.* "$versions"/.in-* 2>/dev/null; }

# 1. Takes in a staged bundle, if there is one: the copy it checked is what's kept.
take_staged() {
    [ -d "$staged" ] || return 0
    if check "$staged"; then
        code=$(info "$work/app" code)
        # The same version staged again is tried afresh.
        rm -rf "$versions/.in-$code" "${versions:?}/$code"
        if mkdir -p "$versions/.in-$code" && cp "$work/bundle.tar.gz" "$work/bundle.sig" "$versions/.in-$code/" &&
            mv "$versions/.in-$code" "$versions/$code"; then
            say "took in $(info "$work/app" version) as $versions/$code"
        else
            record refused "$(info "$work/app" version)" "$current_name" "it couldn't be kept in $versions"
        fi
    else
        # Refused before it's unpacked says no version: the app that staged it knows which it was.
        record refused "$(info "$work/app" version)" "$current_name" "$why"
    fi
    rm -rf "$staged" "$work"
}

# 2. The newest version it has, checked: what it runs from in $pick (and its code in $pick_code, empty for the one it
# was installed with). A kept version that doesn't check out is said and removed.
choose() {
    pick=$LAUNCHER_BUNDLED
    pick_code=
    bundled=$(info "$LAUNCHER_BUNDLED" code)
    number "${bundled:-}" || bundled=0
    for code in $(for dir in "$versions"/*; do [ -d "$dir" ] && echo "${dir##*/}"; done | grep -E '^[0-9]+$' | sort -rn); do
        [ "$code" -gt "$bundled" ] || break
        if check "$versions/$code" "$code"; then
            rm -rf "$current"
            mv "$work/app" "$current"
            rm -rf "$work"
            pick=$current
            pick_code=$code
            return
        fi
        # Genuine, for a newer runtime than this one (an older image taken since): kept for when a newer one comes.
        if $newer_runtime; then continue; fi
        # This machine's fault, not the version's: said, and kept for when it can be checked.
        if $not_now; then say "the version kept as $versions/$code can't be checked now: $why"; continue; fi
        record refused "$code" "$current_name" "the version kept as $versions/$code was removed: $why"
        rm -rf "${versions:?}/$code"
    done
    rm -rf "$work" "$current"
}

on_trial() { [ -n "$pick_code" ] && [ ! -f "$versions/$pick_code/.good" ]; }

# Keeps what runs (code $1, proved) and the newest proved version before it; the rest before it go.
prune() {
    previous=
    for code in $(for dir in "$versions"/*; do [ -f "$dir/.good" ] && echo "${dir##*/}"; done | grep -E '^[0-9]+$' | sort -rn); do
        [ "$code" -lt "$1" ] && { previous=$code; break; }
    done
    for dir in "$versions"/*; do
        [ -d "$dir" ] || continue
        code=${dir##*/}
        number "$code" || { rm -rf "$dir"; continue; }
        if [ "$code" -lt "$1" ] && [ "$code" != "$previous" ]; then rm -rf "$dir"; fi
    done
}

stop_child() {
    stopping=true
    if [ -n "$child" ]; then kill -TERM "$child" 2>/dev/null; fi
}
trap stop_child TERM INT HUP

# Waits for the app to stop (signals forwarded meanwhile); its exit code in $status.
wait_child() {
    while :; do
        wait "$child"
        status=$?
        kill -0 "$child" 2>/dev/null || break
    done
    child=
}

say "relaunch $RELAUNCH_RELEASE, for $LAUNCHER_APP in $LAUNCHER_HOME"
mkdir -p "$versions" 2>/dev/null || say "can't write $LAUNCHER_HOME: running what it was installed with, and no updates"
while :; do
    # A stop before the next version starts ends the launcher as stopped (143), not with the last app's exit code.
    status=143
    stop_if_asked
    tidy
    take_staged
    stop_if_asked
    started=$(date +%s)
    choose
    name=$(info "$pick" version)
    trial=false
    if on_trial; then trial=true; fi
    say "starting $LAUNCHER_APP ${name:-(no version)} from $pick$($trial && echo ', on trial') (checked in $(($(date +%s) - started)) s)"
    LAUNCHER_APP_DIR=$pick
    LAUNCHER_APP_CODE=$(info "$pick" code)
    LAUNCHER_ON_TRIAL=$trial
    export LAUNCHER_APP_DIR LAUNCHER_APP_CODE LAUNCHER_ON_TRIAL
    stop_if_asked
    # The subshell starts with the launcher's trap: a stop caught there before it's reset only sets $stopping, so it
    # checks that before becoming the app; after the reset, a stop simply ends it.
    (trap - TERM INT HUP; if $stopping; then exit 143; fi; cd "$pick" && exec sh -c "exec $LAUNCHER_COMMAND") &
    child=$!
    # A stop that came after the last check but before $child was known: pass it on now.
    if $stopping; then kill -TERM "$child" 2>/dev/null; fi

    if $trial; then
        began=$(date +%s)
        failed=
        while :; do
            if $stopping; then break; fi
            if ! kill -0 "$child" 2>/dev/null; then failed="it stopped before it was healthy"; break; fi
            if (cd "$pick" && eval "$LAUNCHER_HEALTH_CHECK") >/dev/null 2>&1; then break; fi
            # Time since it started, the checks' own included: a check that hangs a while doesn't stretch the trial.
            if [ $(($(date +%s) - began)) -ge "$LAUNCHER_HEALTH_TIMEOUT" ]; then failed="it wasn't healthy within $LAUNCHER_HEALTH_TIMEOUT seconds"; break; fi
            sleep 2
        done
        if [ -n "$failed" ] && ! $stopping; then
            kill -TERM "$child" 2>/dev/null
            wait_child
            # Going back: this one is gone, so it isn't tried again unless staged again, and the one before it runs.
            rm -rf "${versions:?}/$pick_code"
            choose
            record rolled-back "$name" "$(info "$pick" version)" "$failed"
            continue
        fi
        if ! $stopping; then
            : > "$versions/$pick_code/.good"
            record installed "$name" "$current_name" ""
            prune "$pick_code"
        fi
    elif [ -z "$pick_code" ]; then
        # A newer image than the versions it kept: those before it go, but for the newest proved one.
        prune "$bundled"
    fi
    current_name=$name

    wait_child
    if $stopping; then exit "$status"; fi
    if [ -d "$staged" ]; then
        say "$LAUNCHER_APP stopped with an update staged"
        continue
    fi
    say "$LAUNCHER_APP stopped ($status)"
    exit "$status"
done
