#!/bin/bash
# Builds what installs Relayarr on a Mac with Apple silicon: relayarr-mac-arm64-<version>.tar.gz. From a built Relayarr
# (relayarr.jar, its bundle.info and the launcher's relaunch.jar, as the release's build job makes them): makes
# Relayarr.app, the launcher with Relayarr's own Java runtime in it (jlink, exactly runtime.txt's modules; jpackage), and
# adds the launch agent and the scripts that install and uninstall it. An app, as macOS then asks whether "Relayarr" may
# use a drive, not "java". Runs on a Mac with Apple silicon, with Temurin's JDK of runtime.txt's Java. install-mac.sh
# downloads what this makes, checks it and runs its install.sh.
#
#   ./gradlew bundle relaunchJar
#   mac/build-package.sh --version 0.1.400
#
# --built <dir>: a folder with relayarr.jar, bundle.info and relaunch.jar; by default they're taken from build/
# --jdk <dir>:   the JDK jlink makes the runtime from; JAVA_HOME by default
# --out <dir>:   build/mac by default
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
root=$(dirname "$here")
version='' jdk=${JAVA_HOME:-} out="$root/build/mac"
jar="$root/build/libs/relayarr.jar" info="$root/build/bundle-info/bundle.info" launcher="$root/build/relaunch/relaunch.jar"
while [ $# -gt 0 ]; do
    case $1 in
        --version) version=$2 ;;
        --built) jar="$2/relayarr.jar" info="$2/bundle.info" launcher="$2/relaunch.jar" ;;
        --jdk) jdk=$2 ;;
        --out) out=$2 ;;
        *) echo "Unknown option $1" >&2; exit 2 ;;
    esac
    shift 2
done
fail() { echo "$1" >&2; exit 1; }
value() { sed -n "s/^$2=//p" "$1" | head -n 1; }

[ -n "$version" ] || fail "Give a --version"
[ "$(uname -s)/$(uname -m)" = Darwin/arm64 ] || fail "This runs on a Mac with Apple silicon: the runtime is made for the machine it's made on"
for file in "$jar" "$info" "$launcher"; do [ -f "$file" ] || fail "No $file (./gradlew bundle relaunchJar)"; done

# The launcher is what every Mac installed from this trusts to check bundles: exactly the one that's pinned.
[ "$(shasum -a 256 "$launcher" | cut -d' ' -f1)" = "$(sed -n 's/^\([0-9a-f]*\)  relaunch\.jar$/\1/p' "$root/launcher/relaunch.SHA256SUMS")" ] ||
    fail "$launcher isn't the relaunch.jar launcher/relaunch.SHA256SUMS pins"

# Relayarr must run on the runtime it's installed with.
label=io.github.relayarr.relayarr
runtime=$(value "$here/runtime.txt" runtime)
[ "$(plutil -extract EnvironmentVariables.LAUNCHER_RUNTIME raw -o - "$here/$label.plist")" = "$runtime" ] ||
    fail "runtime.txt and $label.plist name different runtimes"
[ "$(value "$info" name)" = relayarr ] && [ "$(value "$info" minMacRuntime)" = "$runtime" ] ||
    fail "$info is for Mac runtime '$(value "$info" minMacRuntime)', and this one is '$runtime'"
[ "$(value "$info" version)" = "$version" ] || fail "$info is version $(value "$info" version), not $version"
[ -x "$jdk/bin/jlink" ] || fail "No JDK at '$jdk': pass --jdk, or set JAVA_HOME"
[ "$(value "$jdk/release" JAVA_VERSION | tr -d '"' | cut -d. -f1)" = "$(value "$here/runtime.txt" java)" ] ||
    fail "$jdk isn't Java $(value "$here/runtime.txt" java)"
grep -q '^IMPLEMENTOR="Eclipse Adoptium"' "$jdk/release" || fail "$jdk isn't Eclipse Temurin"

stage="$out/relayarr"
rm -rf "$stage"
mkdir -p "$stage/app" "$stage/licenses"
cp "$jar" "$info" "$stage/app/"

echo "Relayarr.app: the launcher, on its own Java runtime"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
"$jdk/bin/jlink" --add-modules "$(value "$here/runtime.txt" modules)" --output "$work/runtime" \
    --strip-java-debug-attributes --no-header-files --no-man-pages --compress=zip-6
mkdir "$work/launcher" "$work/icon.iconset"
cp "$launcher" "$work/launcher/relaunch.jar"
icon="$root/assets/relayarr-icon.png"
for size in 16 32 128 256 512; do
    sips -z $size $size "$icon" --out "$work/icon.iconset/icon_${size}x$size.png" > /dev/null
    sips -z $((size * 2)) $((size * 2)) "$icon" --out "$work/icon.iconset/icon_${size}x$size@2x.png" > /dev/null
done
iconutil -c icns "$work/icon.iconset" -o "$work/icon.icns"
# Its version is the runtime's, not Relayarr's: macOS forgets what an unsigned app may read when the app changes, and this
# one then does only when its Java (any update of it) or the launcher does.
"$jdk/bin/jpackage" --type app-image --name Relayarr --mac-package-identifier "$label" --app-version "$runtime" \
    --input "$work/launcher" --main-jar relaunch.jar --runtime-image "$work/runtime" --icon "$work/icon.icns" \
    --java-options -Xmx64m --java-options -XX:+UseSerialGC --dest "$stage"
info_plist="$stage/Relayarr.app/Contents/Info.plist"
plutil -replace LSUIElement -bool true "$info_plist" # never in the Dock
plutil -replace LSMinimumSystemVersion -string 13.0 "$info_plist"
plutil -remove NSMicrophoneUsageDescription "$info_plist" # jpackage's, for every app
# What macOS says under its question, as it asks whether Relayarr may use each.
for what in NSRemovableVolumesUsageDescription NSNetworkVolumesUsageDescription NSDesktopFolderUsageDescription \
    NSDocumentsFolderUsageDescription NSDownloadsFolderUsageDescription; do
    plutil -replace "$what" -string "Relayarr puts your movies and shows there." "$info_plist"
done
plutil -replace NSLocalNetworkUsageDescription -string "Couchdog finds Relayarr on your network." "$info_plist"
codesign --force --sign - "$stage/Relayarr.app"
codesign --verify --strict --deep "$stage/Relayarr.app" || fail "Relayarr.app's signature is broken"
[ -x "$stage/Relayarr.app/Contents/runtime/Contents/Home/bin/java" ] || fail "Relayarr.app has no java to run Relayarr with"

echo "The launch agent, and what installs it"
cp "$root/launcher/update-key.pem" "$here/$label.plist" "$here/install.sh" "$here/uninstall.sh" "$here/relayarr" "$stage/"
cp "$root/LICENSE" "$root/windows/licenses/relaunch.txt" "$stage/licenses/"
chmod 755 "$stage/install.sh" "$stage/uninstall.sh" "$stage/relayarr"

package="relayarr-mac-arm64-$version.tar.gz"
COPYFILE_DISABLE=1 tar --no-xattrs --no-mac-metadata -czf "$out/$package" -C "$out" relayarr
echo "$out/$package ($(($(stat -f %z "$out/$package") / 1000000)) MB)"
