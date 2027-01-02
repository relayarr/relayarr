"""SABnzbd itself, of the version Relayarr runs, with begin-again.py: what it does when its drive loses what was on it.

    pip install -r requirements.txt (SABnzbd's own; `begin_again_test.py --requirements` writes where it is)
    python begin_again_test.py                 every case, side by side
    python begin_again_test.py <case>          one of them
    python begin_again_test.py --real <case>   with a drive of its own, really taken away (an administrator, on a machine
                                               that's thrown away after)
"""
import hashlib
import io
import json
import os
import random
import re
import shutil
import socketserver
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import urllib.parse
import urllib.request
import zipfile
import zlib
from pathlib import Path

WINDOWS = os.name == "nt"
RESOURCES = Path(__file__).resolve().parents[2] / "main" / "resources"
PART = 200_000
CACHE = Path(tempfile.gettempdir()) / "relayarr-sabnzbd-test"
started = time.time()


def say(text):
    print(f"{time.time() - started:6.1f} s  {text}", flush=True)


def check(what, so):
    if not so:
        raise AssertionError(what)
    say(f"ok: {what}")


def until(what, test, seconds=60):
    end = time.time() + seconds
    while time.time() < end:
        try:
            if got := test():
                return got
        except (OSError, KeyError, IndexError, ValueError):
            pass
        time.sleep(0.2)
    raise AssertionError(f"{what}: not in {seconds} s")


def fetched():
    """SABnzbd as apps.json pins it, unpacked once."""
    app = json.loads((RESOURCES / "apps.json").read_text(encoding="utf-8"))["sabnzbd"]
    folder = CACHE / app["version"]
    source = folder / app["run"].split("/")[0]
    if not (folder / "done").exists():
        def get(part):
            data = urllib.request.urlopen(part["urls"][0], timeout=120).read()
            assert hashlib.sha256(data).hexdigest() == part["sha256"], part["urls"][0]
            return io.BytesIO(data)
        with tarfile.open(fileobj=get(app["builds"]["any"])) as archive:
            archive.extractall(folder, filter="data")
        for part in app["builds"]["windows-x64"]["parts"] if WINDOWS else []:
            if part.get("take", "").endswith("/win"):
                with zipfile.ZipFile(get(part)) as archive:
                    for name in archive.namelist():
                        if name.startswith(part["take"] + "/"):
                            archive.extract(name, folder / "zip")
                shutil.copytree(folder / "zip" / part["take"], source / "win", dirs_exist_ok=True)
        (folder / "done").touch()
    return source


# -- A Usenet server --------------------------------------------------------------------------------------------------
SHIFTED = bytes((b + 42) % 256 for b in range(256))
articles, slow = {}, {}


def encoded(data):
    lines = []
    for at in range(0, len(data), 128):
        line = data[at:at + 128].translate(SHIFTED).replace(b"=", b"=}").replace(b"\0", b"=@").replace(b"\n", b"=J").replace(b"\r", b"=M")
        lines.append(b"." + line if line.startswith(b".") else line)
    return b"\r\n".join(lines)


class News(socketserver.StreamRequestHandler):
    def handle(self):
        self.wfile.write(b"200 ready\r\n")
        for raw in self.rfile:
            words = raw.decode("latin-1").split()
            command = words[0].upper() if words else ""
            if command == "QUIT":
                self.wfile.write(b"205 bye\r\n")
                return
            if command in ("BODY", "ARTICLE"):
                name, part = words[1].strip("<>").split("@")[0].rsplit("-", 1)
                file, data = articles[name]
                time.sleep(slow.get(name, 0))
                at = (int(part) - 1) * PART
                piece = data[at:at + PART]
                self.wfile.write(
                    (b"222" if command == "BODY" else b"220") + f" 0 {words[1]}\r\n".encode() + (b"" if command == "BODY" else b"Subject: x\r\n\r\n")
                    + f"=ybegin part={part} total={-(-len(data) // PART)} line=128 size={len(data)} name={file}\r\n=ypart begin={at + 1} end={at + len(piece)}\r\n".encode()
                    + encoded(piece) + f"\r\n=yend size={len(piece)} part={part} pcrc32={zlib.crc32(piece):08x}\r\n.\r\n".encode())
            elif command == "CAPABILITIES":
                self.wfile.write(b"101 these\r\nVERSION 2\r\nREADER\r\n.\r\n")
            elif command == "DATE":
                self.wfile.write(b"111 20270101000000\r\n")
            else:
                self.wfile.write(b"223 0 <x>\r\n" if command == "STAT" else b"281 ok\r\n" if command == "AUTHINFO" else b"500 no\r\n")


class Server(socketserver.ThreadingTCPServer):
    daemon_threads = allow_reuse_address = True

    def handle_error(self, request, address):
        pass


# -- SABnzbd, as Relayarr starts it --------------------------------------------------------------------------------------
# What a case adds before begin-again.py: [at] is the function that stops there, once it has done its work, while `stop` is there.
STOPS = """
import os, time
import sabnzbd.newsunpack, sabnzbd.postproc as post
def stopping(name):
    real = getattr(post, name)
    def work(*args, **more):
        done = real(*args, **more)
        if os.path.exists(r"{stop}"):
            open(r"{stop}.reached", "w").close()
            while os.path.exists(r"{stop}"):
                time.sleep(0.1)
        return done
    setattr(post, name, work)
stopping("{at}")
"""
# The computer going off just as a download is taken again.
GOES_OFF = """
import os
import sabnzbd.nzb.object as made
def off(*args, **more):
    os._exit(9)
made.save_compressed = off
"""


class Case:
    def __init__(self, name, real=False):
        self.base = Path(tempfile.mkdtemp(prefix=f"sab-{name}-")).resolve()
        self.source, self.process, self.real = fetched(), None, real
        self.news = Server(("127.0.0.1", 0), News)
        threading.Thread(target=self.news.serve_forever, daemon=True).start()
        with socketserver.TCPServer(("127.0.0.1", 0), None) as free:
            self.port = free.server_address[1]
        self.drive = RealDrive(self.base) if real else None
        self.library = self.drive.folder / "downloads" if real else self.base / "drive" / "downloads"
        self.incomplete, self.complete = self.library / "incomplete", self.library / "complete"
        self.incomplete.mkdir(parents=True)
        self.complete.mkdir()
        self.data = self.base / "sabnzbd"
        self.data.mkdir()
        self.again, self.stop_here = self.data / "begin-again", self.base / "stop"
        (self.data / "sabnzbd.ini").write_text(f"""__version__ = 19
__encoding__ = utf-8
[misc]
api_key = {'0' * 32}
nzb_key = {'1' * 32}
host_whitelist = localhost,
download_dir = {self.incomplete}
complete_dir = {self.complete}
inet_exposure = 0
check_new_rel = 0
deobfuscate_final_filenames = 0
tray_icon = 0
auto_browser = 0
[acenter]
acenter_enable = 0
[servers]
[[test]]
name = test
displayname = test
host = 127.0.0.1
port = {self.news.server_address[1]}
timeout = 60
connections = 2
ssl = 0
enable = 1
[categories]
[[*]]
name = *
order = 0
pp = 3
script = None
dir = ""
newzbin = ""
priority = 0
[[movies]]
name = movies
order = 0
pp = ""
script = Default
dir = movies
newzbin = ""
priority = -100
""", encoding="utf-8")

    def start(self, before="", answers=True, more=()):
        script = self.data / "run.py"
        parts = [(RESOURCES / "sabnzbd" / name).read_text(encoding="utf-8") for name in (["run-windows.py"] * WINDOWS + ["begin-again.py", "run.py"])]
        found = f"import sys, faulthandler, signal\n" + ("" if WINDOWS else "faulthandler.register(signal.SIGUSR1, all_threads=True)\n") + f"import sys\nsys.path.insert(0, r'{self.source}')\n"
        script.write_text("\n".join([found + before, *parts]), encoding="utf-8")
        env = os.environ | {"RELAYARR_BEGIN_AGAIN": str(self.again), "RELAYARR_RUNS": str(self.source / "SABnzbd.py"), "PYTHONDONTWRITEBYTECODE": "1"}
        with open(self.base / "sab.log", "ab") as log:
            self.process = subprocess.Popen(
                [sys.executable, str(script), "--browser", "0", "--config-file", str(self.data / "sabnzbd.ini"), "--server", f"127.0.0.1:{self.port}", "--logging", "2", *more],
                env=env, stdout=log, stderr=log, cwd=self.source)
        if answers:
            until("SABnzbd answers", lambda: self.api("version"))

    def stops_after(self, at):
        self.stop_here.touch()
        return STOPS.format(stop=self.stop_here, at=at)

    def reached(self):
        until("it's that far", lambda: Path(f"{self.stop_here}.reached").exists())

    def kill(self):
        self.process.kill()
        self.process.wait()

    def api(self, mode, **more):
        query = urllib.parse.urlencode({"mode": mode, "output": "json", "apikey": "0" * 32, **more})
        with urllib.request.urlopen(f"http://127.0.0.1:{self.port}/api?{query}", timeout=10) as answer:
            return json.loads(answer.read())

    def queue(self):
        return [(s["nzo_id"], s["filename"], s["status"] == "Paused") for s in self.api("queue")["queue"]["slots"]]

    def history(self):
        return [(s["nzo_id"], s["status"]) for s in self.api("history")["history"]["slots"]]

    def add(self, name, parts=20, each=0.0, packed=False, **more):
        movie = random.Random(name).randbytes(PART * parts - 7)
        file, data = f"{name}.mkv", movie
        if packed:
            (self.base / file).write_bytes(movie)
            seven = str(self.source / "win" / "7zip" / "7za.exe") if WINDOWS else "7z"
            subprocess.run([seven, "a", "-mx0", f"{name}.7z", file], cwd=self.base, check=True, stdout=subprocess.DEVNULL)
            file, data = f"{name}.7z", (self.base / f"{name}.7z").read_bytes()
        key = f"{name}{self.port}"
        articles[key], slow[key] = (file, data), each
        total = -(-len(data) // PART)
        segments = "".join(f'<segment bytes="{PART}" number="{i}">{key}-{i}@test</segment>' for i in range(1, total + 1))
        nzb = self.base / f"{name}.nzb"
        nzb.write_text(f'<?xml version="1.0" encoding="UTF-8"?><nzb xmlns="http://www.newzbin.com/DTD/2003/nzb"><file poster="a@b.c" date="1700000000" subject="&quot;{file}&quot; yEnc (1/{total})"><groups><group>alt.test</group></groups><segments>{segments}</segments></file></nzb>')
        return self.api("addlocalfile", name=str(nzb), cat="movies", **more)["nzo_ids"][0]

    def lose(self, everything=True):
        """What the drive comes back with: files of the right size with nothing in them, and SABnzbd's details gone."""
        for path in [p for p in self.library.rglob("*") if p.is_file()]:
            if path.parent.name == "__ADMIN__":
                path.write_bytes(b"") if everything else path.unlink()
            elif everything:
                path.write_bytes(bytes(path.stat().st_size))

    def whole(self, *names):
        """Each finished, whole, and nothing of its first try left beside it."""
        found = {p.name: p for p in self.complete.rglob("*") if p.is_file()}
        say(f"finished: {[str(p.relative_to(self.library)) for p in self.library.rglob('*')]}")
        check(f"only what was asked for is there: {sorted(found)}", sorted(found) == sorted(f"{n}.mkv" for n in names))
        for name in names:
            data = found[f"{name}.mkv"].read_bytes()
            check(f"{name} is whole", data == random.Random(name).randbytes(len(data)) and len(data) > PART)
        check("and nothing half done", not [p for p in self.complete.rglob("*") if "_UNPACK_" in p.name] and not any(self.incomplete.iterdir()))

    def done(self, *ids):
        until("they're done", lambda: {i for i, status in self.history() if status == "Completed"} == set(ids) and not self.queue(), 120)
        until("nothing is kept of what's finished", lambda: not [p for p in (self.data / "admin" / "relayarr-kept").iterdir() if p.suffix == ".gz"])
        until("nothing of Relayarr's is left on the drive", lambda: not [*self.library.rglob(".relayarr-*")])

    def close(self):
        if self.process and self.process.poll() is None:
            self.kill()
        if self.drive:
            self.drive.close()


class RealDrive:
    def __init__(self, base):
        if WINDOWS:
            self.image, self.folder = base / "drive.vhdx", Path("R:/")
            script = base / "diskpart.txt"
            script.write_text(f'create vdisk file="{self.image}" maximum=2000 type=expandable\nselect vdisk file="{self.image}"\nattach vdisk\ncreate partition primary\nformat fs=ntfs quick\nassign letter=R\n')
            self.run("diskpart", "/s", str(script))
        else:
            self.folder = base / "drive"
            self.folder.mkdir()
            # A disk that can be pulled out: the kernel's own pretend one, which keeps what reached it while it's gone.
            if subprocess.run(["sudo", "modprobe", "scsi_debug", "dev_size_mb=600"]).returncode:
                self.run("sudo", "apt-get", "install", "-yq", f"linux-modules-extra-{os.uname().release}")
                self.run("sudo", "modprobe", "scsi_debug", "dev_size_mb=600")
            until("the disk", self.disk)
            self.run("sudo", "mkfs.ext4", "-q", f"/dev/{self.disk()}")
            self.mount()
            self.run("sudo", "chown", f"{os.getuid()}:{os.getgid()}", str(self.folder))

    def run(self, *command):
        subprocess.run(command, check=True, stdout=subprocess.DEVNULL)

    def powershell(self, text):
        self.run("powershell", "-NoProfile", "-Command", f"$ErrorActionPreference = 'Stop'; {text}")

    def disk(self):
        return next((d.name for d in Path("/sys/block").glob("sd*") if "scsi_debug" in (d / "device/model").read_text()), None)

    def mount(self):
        self.run("sudo", "mount", f"/dev/{self.disk()}", str(self.folder))

    def away(self):
        if WINDOWS:
            self.powershell(f"Dismount-DiskImage -ImagePath '{self.image}' | Out-Null")
        else:
            self.run("sudo", "sh", "-c", f"echo 1 > /sys/block/{self.disk()}/device/delete")
            self.run("sudo", "umount", "-l", str(self.folder))
        check("the drive is gone", not (self.folder / "downloads").exists())

    def back(self):
        if WINDOWS:
            self.powershell(f"Mount-DiskImage -ImagePath '{self.image}' | Out-Null")
        else:
            host = next(h for h in Path("/sys/class/scsi_host").iterdir() if "scsi_debug" in (h / "proc_name").read_text())
            self.run("sudo", "sh", "-c", f"echo '- - -' > {host}/scan")
            until("the disk", self.disk)
            self.mount()
        until("the drive is back", lambda: (self.folder / "downloads").exists())

    def close(self):
        try:
            self.away()
        except (AssertionError, subprocess.CalledProcessError):
            pass


# -- The cases ------------------------------------------------------------------------------------------------------------
def goes_away(case, how_long=3):
    """The drive goes, with what was last written; Relayarr ends SABnzbd, and starts it again when it's back."""
    if case.real:
        case.drive.away()
        time.sleep(how_long)
        case.kill()
        case.again.touch()
        case.drive.back()
    else:
        case.kill()
        case.again.touch()
        case.lose()


def queued(case):
    """Downloads that were under way, or paused, in their order."""
    case.start()
    one, two, three = case.add("one", parts=80, each=0.5), case.add("two", each=0.05), case.add("three", each=0.05)
    case.api("queue", name="pause", value=two)
    until("a fifth is downloaded", lambda: int(case.api("queue")["queue"]["slots"][0]["percentage"]) >= 20)
    time.sleep(6)  # the pause is kept within 5 s
    before = case.queue()
    goes_away(case)
    case.start()
    after = case.queue()
    check(f"the same downloads, in the same order, and the paused one still is: {before}, {after}", after == before and [q[2] for q in before] == [False, True, False])
    for name in "one", "two", "three":
        slow[f"{name}{case.port}"] = 0
    case.api("queue", name="resume", value=two)
    case.done(one, two, three)
    case.whole("one", "two", "three")


def twice(case):
    """The computer goes off as they begin again."""
    case.start()
    one, two = case.add("one", each=1), case.add("two", each=1)
    before = case.queue()
    goes_away(case)
    case.start(GOES_OFF, answers=False)
    check("it went off", case.process.wait(60) == 9)
    if not case.real:
        case.lose()
    slow.update({f"one{case.port}": 0, f"two{case.port}": 0.2})
    case.start()
    check("they're both still there", [q[0] for q in before] == [one, two] and {q[0] for q in case.queue()} | {h[0] for h in case.history()} == {one, two})
    case.done(one, two)
    case.whole("one", "two")


def finishing(at, packed):
    def case_of(case):
        case.start(case.stops_after(at))
        one = case.add("one", packed=packed)
        case.reached()
        goes_away(case)
        case.stop_here.unlink()
        case.start()
        case.done(one)
        case.whole("one")
    return case_of


def unnoticed(at, packed):
    """Gone and back before Relayarr sees it: SABnzbd ends by itself instead of finishing, and Relayarr starts it again."""
    def case_of(case):
        case.start(case.stops_after(at))
        one = case.add("one", packed=packed)
        case.reached()
        case.drive.away()
        case.drive.back()
        case.stop_here.unlink()
        check("it ends by itself", case.process.wait(90) == 1 and case.again.exists())
        case.start()
        case.done(one)
        case.whole("one")
    return case_of


def forgotten(case):
    """The power goes: no drive was away, but SABnzbd's details are lost."""
    case.start()
    one = case.add("one", each=1)
    case.kill()
    case.lose(everything=False)
    slow[f"one{case.port}"] = 0
    case.start()
    case.done(one)
    case.whole("one")


def repaired(case):
    """SABnzbd's own repair, which adds what it finds under ids of its own."""
    case.start()
    one, two = case.add("one", each=1), case.add("two", each=1)
    case.kill()
    slow.update({f"one{case.port}": 0.2, f"two{case.port}": 0.2})
    case.start(more=["--repair-all"])
    check("each is there once", {q[0] for q in case.queue()} | {h[0] for h in case.history()} == {one, two})
    case.api("resume")  # it's paused after a repair, until someone looks
    case.done(one, two)
    case.whole("one", "two")


def deleted(case):
    """What someone deletes never comes back: queued, or as it's unpacked."""
    case.start()
    one, two = case.add("one", each=1), case.add("two", each=1)
    case.api("queue", name="delete", value=one, del_files=1)
    case.api("queue", name="delete", value=two, del_files=0)
    until("they're gone", lambda: not case.queue())
    case.kill()
    case.again.touch()
    case.start()
    time.sleep(2)
    check("they stay gone", not case.queue() and not case.history())


CASES = {"queued": queued, "twice": twice, "unpacking": finishing("unpacker", True), "moving": finishing("move_to_path", False), "forgotten": forgotten, "repaired": repaired, "deleted": deleted}
REAL = {"queued": queued, "unpacking": CASES["unpacking"], "moving": CASES["moving"], "unnoticed-unpacking": unnoticed("unpacker", True), "unnoticed-moving": unnoticed("move_to_path", False)}


def main():
    real = "--real" in sys.argv
    names = [a for a in sys.argv[1:] if not a.startswith("--")]
    if "--requirements" in sys.argv:
        print(fetched() / "requirements.txt")
    elif names:
        case = Case(names[0], real)
        try:
            (REAL if real else CASES)[names[0]](case)
        except BaseException:
            if not WINDOWS:
                import faulthandler, signal
                print("TEST'S THREADS", flush=True); faulthandler.dump_traceback(sys.stdout, all_threads=True)
                os.system("ss -tanp | grep 127.0.0.1")
                case.process.send_signal(signal.SIGUSR1); time.sleep(1)
            log = (case.base / "sab.log").read_text(encoding="utf-8", errors="replace").splitlines()
            print("\n".join([l for l in log if re.search("Relayarr|ERROR|Error|WARNING", l)][-40:] + ["...", *log[-260:]]))
            raise
        finally:
            case.close()
    else:
        fetched()
        running = {name: subprocess.Popen([sys.executable, __file__, name], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace") for name in CASES}
        for name, process in running.items():
            print(f"== {name}\n{process.communicate(timeout=300)[0]}", flush=True)
        failed = [name for name, process in running.items() if process.returncode]
        sys.exit(f"Failed: {', '.join(failed)}" if failed else 0)


main()
