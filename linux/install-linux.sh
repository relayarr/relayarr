#!/bin/sh
# Installs Relayarr on this Linux computer, with Docker or Podman, or updates it:
#
#   curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-linux.sh | sh
#
# It downloads the latest release's Linux package, checks that it's the one Relayarr signed, and runs the installer in it
# (linux/setup.sh), as whoever runs this. Everything is in ~/relayarr, and in the container's own volume. Safe to run again.
# Each release publishes this script.
#
# To see its page's address, and the setup code:  … | sh -s -- link
# To set a new password for Relayarr's page:   … | sh -s -- reset-password
# To uninstall Relayarr, keeping its data:     … | sh -s -- uninstall
set -eu

fail() { echo "$1" >&2; exit 1; }
fetch() { curl -q -fL --proto "=https" --retry 3 "$@"; }
# relayarr.json as the release workflow writes it: one line, its Linux package's own part with nothing nested in it.
field() {
    got=$(sed -n "$1" relayarr.json | head -n 1)
    [ -n "$got" ] && printf '%s' "$got"
}
package_field() { field 's/.*"linuxInstall":{[^}]*"'"$1"'":"\([^"]*\)".*/\1/p'; }
# For what was asked at a terminal: this script may itself be what's on the input.
at_terminal() { if (: < /dev/tty) 2> /dev/null; then "$@" < /dev/tty; else "$@" < /dev/null; fi; }

# All in a function, so a download of this cut short runs none of it.
main() {
    [ "$(uname -s)" = Linux ] || fail "This installs Relayarr on Linux. For other computers: https://github.com/relayarr/relayarr#running-it"
    # With sudo it would all be root's, and the next run without it wouldn't find it.
    [ "$(id -u)" != 0 ] || [ -z "${SUDO_UID:-}" ] || [ "$SUDO_UID" = 0 ] ||
        fail "Run this again without sudo. It asks for your password only if Docker needs it."
    [ -n "${HOME:-}" ] && [ -d "$HOME" ] || fail "Couldn't install Relayarr. $(id -un) has no home folder."

    # What's installed does the rest itself.
    if [ $# -gt 0 ]; then
        [ -f "$HOME/relayarr/linux/setup.sh" ] || fail "Relayarr isn't installed for $(id -un) by this command."
        at_terminal sh "$HOME/relayarr/linux/setup.sh" "$@"
        return
    fi

    for needed in openssl tar sha256sum; do
        command -v "$needed" > /dev/null 2>&1 || fail "Relayarr's installer needs $needed, which isn't on this computer. Install it, then run this again."
    done

    site=https://github.com
    work=$(mktemp -d)
    trap 'rm -rf "$work"' EXIT
    trap 'exit 1' HUP INT TERM
    cd "$work"

    fetch -sS -o relayarr.json "$site/relayarr/relayarr/releases/latest/download/relayarr.json" ||
        fail "Couldn't reach github.com. Check this computer's connection and try again."
    version=$(field 's/.*"versionName":"\([0-9.]*\)".*/\1/p') || fail "Couldn't read the latest release. Try again."
    path=$(package_field path) || fail "Relayarr $version isn't available for Linux. See https://github.com/relayarr/relayarr/releases"

    echo "Downloading Relayarr $version"
    fetch -sS -o package.tar.gz "$site$path" || fail "Couldn't download Relayarr. Check this computer's connection and try again."

    # Relayarr's update key (launcher/update-key.pem), whose private half only its releases are signed with.
    cat > key.pem << 'KEY'
-----BEGIN PUBLIC KEY-----
MIIBojANBgkqhkiG9w0BAQEFAAOCAY8AMIIBigKCAYEAwIarZYnkp6phtWnP6Zts
G8Rs3XC/Ca0IxG2AMyiJ5a23L+oACObnHE0D2HoQT23b5dhZLwh7UexM2CZsbiYp
IclkRT38Ww8TlWOl4LUaGigXaUaWSmbL/pjERtv4x4D12tUMZNo8kpg1+ZSSNupJ
oI7JFrfoaLM7Ow44YeBb7vN5xZErg12eQCxljt+/y/IrZYtOS4U+fzCo5PqYqo3i
yuV5HROBdrXPzumDwSmsH5T9tHZhNQWikX8kQwMIIknJj022iDflVA69pkWElv8M
rToEtgmmPphZacnZIGB84bpuoghJiOznrBc+XxLKFdhC4NXMaDU1cKvus2dTf6qA
7QhdcyIr4RDmEY3ezS+efYTyv26nKhWSzwWlaxWyqCNnwTnq1a8FveyNzcI/yrZA
ZxxUT8pglBO5dE0SpbxB9eaymJ3YjXmu3PjkcejtfUMDkTL+b/4+SC0VetBfNzTO
gKGglHnXFWyv5hzCLERcxl7YZ8xtP3/KcsIM28oKuPAPAgMBAAE=
-----END PUBLIC KEY-----
KEY
    package_field signature | openssl base64 -d -A > signature || fail "Couldn't check the download. Try again."
    [ "$(sha256sum package.tar.gz | cut -d' ' -f1)" = "$(package_field sha256)" ] &&
        openssl dgst -sha256 -verify key.pem -signature signature package.tar.gz > /dev/null 2>&1 ||
        fail "Couldn't install Relayarr. The download isn't the one Relayarr published. Try again."

    # What the image is built from is read in it by another user, whatever umask this person has.
    umask 022
    tar -xzf package.tar.gz --no-same-owner
    at_terminal sh ./relayarr/linux/setup.sh
}

main "$@"
