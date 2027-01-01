#!/usr/bin/env python3
"""Pins the Python libraries SABnzbd needs on Windows and on a Mac, for Relayarr to fetch beside SABnzbd's source.

Relayarr runs SABnzbd from its source there, as on Linux, on a Python the build brings, with SABnzbd's requirements
installed from wheels: this script makes the lock file of those wheels for one SABnzbd version, on the system it's for.
Why not SABnzbd's own builds for them: on Windows, a frozen SABnzbd takes any start in session 0 (where every process a
Windows service starts runs) for being started by the service manager, and exits; on a Mac, its app is a disk image,
with an icon and a menu of its own. (On Windows Relayarr ran as a service at first; from source it also starts without the
icon, the notifications and the settings in the registry that SABnzbd's own build has: see docs/setup.md.)

    python tools/lock-sabnzbd.py 5.1.3

Run it on the system the lock is for, on the Python SABnzbd will run on there (apps.json's: CPython 3.14, for x64 on
Windows, for Apple silicon on a Mac), as what SABnzbd needs differs by both. It resolves SABnzbd's own requirements.txt
at that tag, binary wheels only, and writes src/main/resources/sabnzbd/<windows or macos>-<version>.lock: one line per
wheel, as pip's own direct reference with its hash, and its size for Relayarr's progress:

    cffi @ https://files.pythonhosted.org/.../cffi-2.1.0-cp314-cp314-win_amd64.whl --hash=sha256:...  # size: 182375

Every address, hash and size is PyPI's own, checked against the file downloaded. The lock is then checked as pip checks
it (pip download --require-hashes --only-binary :all: --no-deps). sgmllib3k (feedparser's) has no wheel on PyPI: it's
one file of Python, which Relayarr takes from its source package, pinned in apps.json; it's left out of the lock.

SABnzbd's requirements.txt pins most libraries but not every indirect one, so running it again later may pick newer
indirect dependencies: a new lock is a new pin, to be tried (and its tree hash worked out with relayarr tree-of) as one.
"""

import hashlib
import json
import pathlib
import re
import subprocess
import sys
import tempfile
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
NO_WHEEL = {"sgmllib3k"}
# Each system's name in its lock file, how the lock's first line says it, and the wheels it takes (a Mac's: those for
# macOS 13 or older: older than the oldest Relayarr installs on, 15).
SYSTEMS = {"win32": ("windows", "on Windows", "win_amd64"), "darwin": ("macos", "on a Mac", "macosx_13_0_arm64")}


def pip(*args: str) -> None:
    subprocess.run([sys.executable, "-m", "pip", "--disable-pip-version-check", *args], check=True)


def normal(name: str) -> str:
    return re.sub(r"[-_.]+", "-", name).lower()


def pypi_file(name: str, version: str, filename: str) -> dict:
    with urllib.request.urlopen(f"https://pypi.org/pypi/{name}/{version}/json", timeout=60) as answer:
        release = json.load(answer)
    for file in release["urls"]:
        if file["filename"] == filename:
            return file
    raise SystemExit(f"PyPI has no {filename} for {name} {version}")


def main() -> None:
    if sys.platform not in SYSTEMS:
        raise SystemExit("Run this on Windows or a Mac: the lock is for the system it's made on (see its notes).")
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    sabnzbd = sys.argv[1]
    python = f"{sys.version_info.major}.{sys.version_info.minor}"
    system, where, platform = SYSTEMS[sys.platform]
    abi = "cp" + python.replace(".", "")
    only = ["--platform", platform, "--implementation", "cp", "--only-binary", ":all:",
            "--python-version", python, "--abi", abi, "--abi", "abi3", "--abi", "none"]
    with tempfile.TemporaryDirectory() as work:
        work = pathlib.Path(work)
        requirements = work / "requirements.txt"
        url = f"https://raw.githubusercontent.com/sabnzbd/sabnzbd/{sabnzbd}/requirements.txt"
        with urllib.request.urlopen(url, timeout=60) as answer:
            requirements.write_bytes(answer.read())
        # The one without a wheel is built here only so the resolver can go on; it isn't in the lock.
        local = work / "local"
        pinned = {normal(line.split("==")[0]): line.split("#")[0].split(";")[0].strip()
                  for line in requirements.read_text().splitlines() if "==" in line and not line.startswith("#")}
        for name in NO_WHEEL:
            pip("wheel", "--no-deps", "-w", str(local), pinned.get(name, name))
        wheels = work / "wheels"
        pip("download", *only, "--find-links", str(local), "-d", str(wheels), "-r", str(requirements))
        lines = []
        for wheel in sorted(wheels.glob("*.whl"), key=lambda p: p.name.lower()):
            name, version = wheel.name.split("-")[0:2]
            if normal(name) in NO_WHEEL:
                continue
            file = pypi_file(name, version, wheel.name)
            got = hashlib.sha256(wheel.read_bytes()).hexdigest()
            if got != file["digests"]["sha256"] or wheel.stat().st_size != file["size"]:
                raise SystemExit(f"{wheel.name} isn't the file PyPI lists")
            lines.append(f"{normal(name)} @ {file['url']} --hash=sha256:{got}  # size: {file['size']}")
        lock = ROOT / "src" / "main" / "resources" / "sabnzbd" / f"{system}-{sabnzbd}.lock"
        lock.parent.mkdir(parents=True, exist_ok=True)
        header = [
            f"# SABnzbd {sabnzbd}'s requirements {where} (CPython {python}, {platform}), binary wheels only.",
            "# Made by tools/lock-sabnzbd.py: don't edit by hand. sgmllib3k is in apps.json (no wheel).",
        ]
        lock.write_text("\n".join(header + lines) + "\n", newline="\n")
        # Checked as pip checks a lock: every line's hash, wheels only.
        pip("download", *only, "--require-hashes", "--no-deps", "-d", str(work / "check"), "-r", str(lock))
        print(f"{lock.relative_to(ROOT)}: {len(lines)} wheels")


if __name__ == "__main__":
    main()
