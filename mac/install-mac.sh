#!/bin/sh
# Installs Relayarr on this Mac, or updates it:
#
#   curl -fsSL https://github.com/relayarr/relayarr/releases/latest/download/install-mac.sh | sh
#
# It downloads the latest release's Mac package, checks that it's the one Relayarr signed, and runs the installer in it
# (mac/install.sh), as whoever runs this: no sudo, nothing outside their own Library. Safe to run again. Each release
# publishes this script.
#
# To set a new password for Relayarr's page:   … | sh -s -- reset-password
# To uninstall Relayarr, keeping its data:     … | sh -s -- uninstall
# To delete its data too:                      … | sh -s -- uninstall --data
set -eu

fail() { echo "$1" >&2; exit 1; }
fetch() { curl -q -fL --proto "=https" --retry 3 "$@"; }
field() { plutil -extract "$1" raw -o - relayarr.json 2> /dev/null; }

# All in a function, so a download of this cut short runs none of it.
main() {
    [ "$(uname -s)" = Darwin ] || fail "This installs Relayarr on a Mac. For other computers: https://github.com/relayarr/relayarr#running-it"
    # macOS's own programs, never another by the same name first on the PATH of whoever runs this.
    PATH=/usr/bin:/bin:/usr/sbin:/sbin
    export PATH
    [ "$(id -u)" != 0 ] || fail "Run this again without sudo."

    # What's installed does the rest itself.
    if [ $# -gt 0 ]; then
        data="$HOME/Library/Application Support/Relayarr"
        # Beside the program, what an install cut short was putting in or taking out.
        for program in program program.old program.new; do
            [ ! -x "$data/$program/relayarr" ] || exec "$data/$program/relayarr" "$@"
        done
        if [ "$1" = uninstall ] && [ -d "$data" ]; then
            # Never said with their library in it, by name or by link (uninstall.sh refuses that one too).
            for name in RELAYARR_MEDIA RELAYARR_MOVIES_FOLDER RELAYARR_TV_FOLDER RELAYARR_DOWNLOADS_FOLDER; do
                media=$(sed -n "s/^[[:space:]]*$name[[:space:]]*=[[:space:]]*//p" "$data/relayarr.env" 2> /dev/null | sed -e 's/[[:space:]]*$//' -e 's/^"\(.*\)"$/\1/' | tail -n 1)
                case $media in
                    '' | /*) ;;
                    *) fail "Relayarr is uninstalled. Your data is still in $data." ;;
                esac
                if [ -n "$media" ] && media=$(cd "$media" 2> /dev/null && pwd -P); then
                    while [ -n "$media" ]; do
                        [ ! "$media" -ef "$data" ] || fail "Relayarr is uninstalled. Your data is still in $data, and so is your library."
                        media=${media%/*}
                    done
                fi
            done
            fail "Relayarr is uninstalled. Your data is still in $data. To delete it too: rm -rf '$data'"
        fi
        fail "Relayarr isn't installed for $(id -un) on this Mac."
    fi

    [ "$(sysctl -n hw.optional.arm64 2> /dev/null || echo 0)" = 1 ] ||
        fail "Relayarr needs a Mac with Apple silicon (M1 or newer). For other computers: https://github.com/relayarr/relayarr#running-it"
    [ "$(sw_vers -productVersion | cut -d. -f1)" -ge 15 ] ||
        fail "Relayarr needs macOS 15 or newer. Update this Mac in Software Update, then try again."

    site=https://github.com
    work=$(mktemp -d)
    trap 'rm -rf "$work"' EXIT
    cd "$work"

    fetch -sS -o relayarr.json "$site/relayarr/relayarr/releases/latest/download/relayarr.json" ||
        fail "Couldn't reach github.com. Check this Mac's connection and try again."
    version=$(field versionName) || fail "Couldn't read the latest release. Try again."
    path=$(field mac.path) || fail "Relayarr $version isn't available for Mac. See https://github.com/relayarr/relayarr/releases"

    echo "Downloading Relayarr $version"
    fetch -# -o package.tar.gz "$site$path" || fail "Couldn't download Relayarr. Check this Mac's connection and try again."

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
    field mac.signature | openssl base64 -d -A > signature || fail "Couldn't check the download. Try again."
    [ "$(shasum -a 256 package.tar.gz | cut -d' ' -f1)" = "$(field mac.sha256)" ] &&
        openssl dgst -sha256 -verify key.pem -signature signature package.tar.gz > /dev/null 2>&1 ||
        fail "Couldn't install Relayarr. The download isn't the one Relayarr published. Try again."

    tar -xzf package.tar.gz --no-same-owner
    ./relayarr/install.sh < /dev/null
}

main "$@"
