#!/usr/bin/env python3
"""Keeps this folder the same in Couchdog, Relayarr and the connectors, which each have a copy of it: every file as
shared.txt says, by its sha256, so a change made in only one of them is noticed there. It's changed in Couchdog's
repository, which raises the version (--write), and the whole folder is then copied to the others.

  check.py            fails where a file isn't as shared.txt says, or its program isn't as expects.md says; run by each
                      one's CI
  check.py --write    after a change: raises the version and writes each file's sha256
  check.py --copies   Couchdog's CI: also reads the others' lists on GitHub. One with the same version and other files
                      fails; an older one, or one that can't be read, is only said
"""
import hashlib
import pathlib
import re
import sys
import urllib.error
import urllib.request
import xml.etree.ElementTree

HERE = pathlib.Path(__file__).resolve().parent
LIST = "shared.txt"
COPIES = {
    "Relayarr": "https://raw.githubusercontent.com/relayarr/relayarr/main/windows/starter/shared/shared.txt",
    "The Internet Archive connector": "https://raw.githubusercontent.com/couchdog-tv/couchdog-archive/main/windows/starter/shared/shared.txt",
}


def sums(folder):
    # As git keeps them, whatever line endings a checkout on Windows has.
    return {f.name: hashlib.sha256(f.read_bytes().replace(b"\r\n", b"\n")).hexdigest()
            for f in sorted(folder.iterdir()) if f.is_file() and f.name != LIST}


def read(text):
    lines = [line.split() for line in text.splitlines() if line.strip()]
    return int(lines[0][1]), {name: digest for digest, name in lines[1:]}


def problems(folder):
    version, listed = read((folder / LIST).read_text(encoding="utf-8"))
    there = sums(folder)
    return [f"{name} isn't as version {version} of the shared starter has it"
            for name in sorted(listed.keys() | there.keys()) if listed.get(name) != there.get(name)]


def unmet(starter):
    """What of expects.md isn't so for the program whose starter folder this is, as far as its text says."""
    def text(path):
        return path.read_text(encoding="utf-8-sig") if path.is_file() else ""

    program = re.sub(r"//.*", "", text(starter / "Program.cs"))
    wrong = [f"Program.cs should call {call} {'twice, for start and open' if times == 2 else 'for ' + what}"
             for call, times, what in (("Running.Run(", 1, "run"), ("Running.LetStart(", 2, ""), ("Stopped.Clear(", 1, "unregister"))
             if program.count(call) < times]
    named = re.search(r"^\s*// Updated by: (\S+)", text(starter / "Own.cs"), re.M)
    updater = named.group(1) if named else "update.ps1"
    # Its own id, as another program's copied along would pass for it.
    roots = [xml.etree.ElementTree.parse(f).getroot() for f in sorted(starter.parent.glob("*.xml"))]
    ids = [root.findtext("id", "").strip() for root in roots if root.tag == "starter"]
    if len(ids) != 1:
        return wrong + [f"beside the starter folder there should be one .xml for it, and there are {len(ids)}"]
    if not re.search(r"Software[\\/]+" + re.escape(ids[0]) + "-Stopped", text(starter.parent / updater), re.I):
        wrong.append(f"{updater} doesn't look at HKCU\\Software\\{ids[0]}-Stopped, so an update would start what they stopped")
    return wrong


def compared(mine, theirs, who):
    """What to say of a copy, and whether it's wrong."""
    if theirs[0] == mine[0]:
        return (f"{who} has version {mine[0]} too", False) if theirs[1] == mine[1] else (f"{who} says version {mine[0]}, with other files", True)
    if theirs[0] > mine[0]:
        return f"{who} has version {theirs[0]}, newer than {mine[0]} here: change it here first", True
    return f"{who} has version {theirs[0]}, older than {mine[0]} here: copy it there", False


def main(arguments):
    if "--write" in arguments:
        version = read((HERE / LIST).read_text(encoding="utf-8"))[0] + 1 if (HERE / LIST).exists() else 1
        text = f"version {version}\n" + "".join(f"{digest}  {name}\n" for name, digest in sums(HERE).items())
        (HERE / LIST).write_bytes(text.encode())
        print(f"Version {version}. Copy the folder to the others.")
        return 0
    wrong = problems(HERE)
    for line in wrong:
        print(f"::error::{line}")
    if wrong:
        print("This folder is the same in Couchdog, Relayarr and the connectors, and is changed only in Couchdog's repository. Copy it from there whole.")
    for line in unmet(HERE.parent):
        print(f"::error::{line} (shared/expects.md)")
        wrong.append(line)
    if "--copies" in arguments and not wrong:
        mine = read((HERE / LIST).read_text(encoding="utf-8"))
        for who, url in COPIES.items():
            try:
                with urllib.request.urlopen(url, timeout=20) as answer:
                    said, bad = compared(mine, read(answer.read().decode()), who)
            except urllib.error.HTTPError as e:
                said, bad = (f"{who} has no copy yet" if e.code == 404 else f"{who}'s copy can't be read ({e.code})"), False
            except OSError as e:
                said, bad = f"{who}'s copy can't be read ({e})", False
            print(f"::error::{said}" if bad else said)
            if bad:
                wrong.append(said)
    return 1 if wrong else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
