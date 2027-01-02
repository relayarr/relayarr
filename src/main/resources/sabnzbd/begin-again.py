# Keeps each of SABnzbd's downloads safe from a drive that goes away: what was last written to it is lost, though SABnzbd has
# it down as done, and so are the details SABnzbd keeps there, without which it forgets the download.
#
# So each download's NZB, and how SABnzbd is to go about it, are kept in SABnzbd's own data, from when it's added until it's
# in the history with its files safely on their drive, or is deleted. Nothing else takes them away. At its start, SABnzbd
# begins again what its drive was away for (all of them, when RELAYARR_BEGIN_AGAIN is there), and what it no longer has. Each
# keeps its id, which Sonarr and Radarr know it by, and its place.
#
# Run by Relayarr before SABnzbd's own start.
import errno
import glob
import gzip
import json
import logging
import os
import shutil
import sys
import tempfile
import threading
import time

# What starts SABnzbd here (on Windows, this same file does), with its own folder beside it or around it.
runs = os.environ.get("RELAYARR_RUNS")
if runs:
    beside = os.path.dirname(os.path.abspath(runs))
    sys.path[:0] = [beside] + glob.glob(os.path.join(glob.escape(beside), "SABnzbd-*", ""))

import sabnzbd

sabnzbd.FOUNDATION = False  # as Relayarr starts it on a Mac: no icon

import sabnzbd.directunpacker
import sabnzbd.postproc
from sabnzbd.constants import ATTRIB_FILE, JOB_ADMIN, Status
from sabnzbd.database import HistoryDB
from sabnzbd.filesystem import save_data
from sabnzbd.nzb.object import NzoAttributeSaver
from sabnzbd.nzbparser import process_single_nzb
from sabnzbd.nzbqueue import NzbQueue
from sabnzbd.postproc import PostProcessor, prepare_extraction_path

AGAIN = os.environ["RELAYARR_BEGIN_AGAIN"]
KEEP_EVERY = 5
# A disk that keeps failing isn't one that was away: the download fails after this many.
TRIES = 3
# What a drive that's there can answer: full; not theirs to write to; or that it can't say whether a file is on it yet. Not on
# Windows, where Python has the same few numbers for a drive that's gone.
FULL = {errno.ENOSPC, errno.EDQUOT}
CANT_SAY = set() if os.name == "nt" else {errno.EINVAL, errno.ENOTSUP, errno.ENOSYS}
THERE = FULL | CANT_SAY | (set() if os.name == "nt" else {errno.EACCES, errno.EPERM})

read_queue, save_queue, remove_queued = NzbQueue.read_queue, NzbQueue.save, NzbQueue.remove
remove_multiple = NzbQueue.remove_multiple
remove_finishing, add_to_history = PostProcessor.delete, HistoryDB.add_history_db


# -- What's kept -------------------------------------------------------------------------------------------------------
class Kept:
    """The downloads that aren't finished, in their order, by id: in `downloads.json`, with each one's NZB beside it."""

    def __init__(self, folder):
        self.folder, self.lock, self.jobs = folder, threading.RLock(), {}
        os.makedirs(folder, mode=0o700, exist_ok=True)
        try:
            with open(self.path("downloads.json"), encoding="utf-8") as file:
                self.jobs = json.load(file)
        except FileNotFoundError:
            pass
        except ValueError:
            logging.warning("Relayarr: what was kept of SABnzbd's downloads can't be read", exc_info=True)

    def path(self, name):
        return os.path.join(self.folder, name)

    def nzb(self, nzo_id):
        return self.path(f"{nzo_id}.gz")

    def write(self, name, write):
        """A whole file or none, for whoever runs Relayarr alone: an NZB's links and passwords are in it."""
        new = self.path(f"{name}.new")
        with open(new, "wb", opener=lambda path, flags: os.open(path, flags, 0o600)) as file:
            write(file)
            file.flush()
            os.fsync(file.fileno())
        os.replace(new, self.path(name))
        flush_folder(self.folder)

    def save(self, jobs):
        # In their order, which comparing the two wouldn't see.
        if list(jobs.items()) != list(self.jobs.items()):
            self.write("downloads.json", lambda file: file.write(json.dumps(jobs).encode()))
            self.jobs = jobs

    def change(self, nzo_id, **what):
        with self.lock:
            if nzo_id in self.jobs:
                self.save({**self.jobs, nzo_id: {**self.jobs[nzo_id], **what}})

    def keep(self):
        """As SABnzbd has them now. One it doesn't have is between its two queues, or has still to begin again."""
        with self.lock:
            jobs = {}
            for job in list(sabnzbd.PostProcessor.history_queue) + list(sabnzbd.NzbQueue._NzbQueue__nzo_list):
                # One whose NZB is still to come (futuretype) is in SABnzbd's own data already.
                if job.futuretype or not job.nzo_id or not job.work_name or job.status in (Status.COMPLETED, Status.FAILED):
                    continue
                try:
                    if not os.path.exists(self.nzb(job.nzo_id)):
                        nzb = glob.glob(os.path.join(glob.escape(job.admin_path), "*.gz"))[0]
                        with gzip.open(nzb) as whole:
                            while whole.read(1 << 20):
                                pass
                        with open(nzb, "rb") as file:
                            self.write(f"{job.nzo_id}.gz", lambda copy: shutil.copyfileobj(file, copy))
                    jobs[job.nzo_id] = {
                        **self.jobs.get(job.nzo_id, {"made": [], "again": False, "tries": 0}),
                        "folder": job.work_name,
                        "filename": job.filename,
                        "attributes": {name: getattr(job, name) for name in NzoAttributeSaver},
                        "paused": job.status == Status.PAUSED,
                    }
                except Exception:
                    logging.warning("Relayarr: %s couldn't be kept", job.final_name, exc_info=True)
            self.save({**jobs, **{nzo_id: job for nzo_id, job in self.jobs.items() if nzo_id not in jobs}})
            drive.watch(bool(self.jobs))

    def let_go(self, nzo_id):
        with self.lock:
            self.save({other: job for other, job in self.jobs.items() if other != nzo_id})
            if os.path.exists(self.nzb(nzo_id)):
                os.remove(self.nzb(nzo_id))

    def keep_on(self):
        while True:
            time.sleep(KEEP_EVERY)
            try:
                self.keep()
            except Exception:
                logging.warning("Relayarr: SABnzbd's downloads couldn't be kept", exc_info=True)


# -- Their drive -------------------------------------------------------------------------------------------------------
def flush_folder(folder):
    if os.name != "nt":
        flush(folder, os.O_RDONLY)


def flush(path, how):
    try:
        file = os.open(path, how)
    except PermissionError:
        return
    try:
        os.fsync(file)
    except OSError as e:
        if e.errno not in CANT_SAY:
            raise
    finally:
        os.close(file)


HELD = ".relayarr-"


def held_on(folder):
    """A file of no one's, on [folder]'s drive: gone once it's closed, but on Windows when its drive went first."""
    return tempfile.TemporaryFile(dir=folder, prefix=HELD, buffering=0)


def try_writing(file):
    file.write(b".")
    os.fsync(file.fileno())


class Drive:
    """The drive SABnzbd saves to, and whether it has been there all along: a file held open on it ends with it."""

    def __init__(self, folders):
        self.folders, self.held = folders, None
        for left in [path for folder in folders for path in glob.glob(os.path.join(glob.escape(folder), f"{HELD}*"))]:
            try:
                os.remove(left)
            except OSError:
                pass

    def watch(self, needed):
        """Only while there's a download, as a drive with an open file on it can't be ejected."""
        if needed and self.held is None:
            try:
                self.held = [held_on(folder) for folder in self.folders]
                for file in self.held:
                    try_writing(file)
            except OSError as e:
                self.held = [] if e.errno in THERE else False
        elif not needed and self.held is not None:
            held, self.held = self.held or [], None
            for file in held:
                try:
                    file.close()
                except OSError:
                    pass

    def stayed(self):
        if self.held is False:
            return False
        try:
            for file in self.held or []:
                try_writing(file)
        except OSError as e:
            return e.errno in FULL
        return True

    def answers(self):
        try:
            for folder in self.folders:
                with held_on(folder) as file:
                    try_writing(file)
        except OSError as e:
            return e.errno in THERE
        return True


def is_safe(storage):
    """Whether what's in [storage] is on its drive, which was there all along."""
    try:
        if storage and os.path.isfile(storage):
            flush(storage, os.O_RDWR)
            flush_folder(os.path.dirname(storage))
        elif storage:
            for folder, _, names in os.walk(storage):
                for name in names:
                    flush(os.path.join(folder, name), os.O_RDWR)
                flush_folder(folder)
            flush_folder(os.path.dirname(storage))
    except OSError:
        logging.warning("Relayarr: %s couldn't be saved", storage, exc_info=True)
        return False
    return drive.stayed()


# -- SABnzbd's own work, with that around it -----------------------------------------------------------------------------
def save_and_keep(queue, *args, **kwargs):
    save_queue(queue, *args, **kwargs)
    try:
        kept.keep()
    except Exception:
        logging.warning("Relayarr: SABnzbd's downloads couldn't be kept", exc_info=True)


def remove_and_let_go(queue, nzo_id, cleanup=True, delete_all_data=True):
    job = remove_queued(queue, nzo_id, cleanup=cleanup, delete_all_data=delete_all_data)
    # Not as it's unpacked (cleanup), nor as a new one takes its id (delete_all_data).
    if cleanup and delete_all_data:
        kept.let_go(nzo_id)
    return job


def remove_multiple_and_let_go(queue, nzo_ids, delete_all_data=True):
    removed = remove_multiple(queue, nzo_ids, delete_all_data)
    for nzo_id in removed:
        kept.let_go(nzo_id)
    return removed


def remove_finishing_and_let_go(finishing, nzo_id, del_files=False):
    remove_finishing(finishing, nzo_id, del_files)
    if all(job.nzo_id != nzo_id for job in finishing.history_queue):
        kept.let_go(nzo_id)


def prepare_and_note(job):
    """The folders it's unpacked in, which go when it begins again."""
    made = prepare_extraction_path(job)
    unpacking, unpacked, _, shared, _ = made
    if not shared:
        kept.change(job.nzo_id, made=[unpacking, unpacked])
    return made


def finish(history, job, storage, *more):
    """In the history only once it's safely saved, as Sonarr and Radarr then take it, or give up on it."""
    entry = kept.jobs.get(job.nzo_id)
    if entry and not is_safe(storage if job.status == Status.COMPLETED else None):
        if entry["tries"] < TRIES:
            logging.warning("Relayarr: the drive was away while %s was finished, so it begins again", job.final_name)
            kept.change(job.nzo_id, tries=entry["tries"] + 1)
            # Relayarr ends SABnzbd here while the drive stays away.
            while not drive.answers():
                time.sleep(1)
            open(AGAIN, "w").close()
            os._exit(1)
        job.status, job.fail_msg = Status.FAILED, "Couldn't save it: its disk may be failing"
    add_to_history(history, job, storage, *more)
    kept.let_go(job.nzo_id)


# -- At its start --------------------------------------------------------------------------------------------------------
def begin_again(queue, nzo_id, entry):
    remove_finishing(sabnzbd.PostProcessor, nzo_id)
    remove_queued(queue, nzo_id, delete_all_data=False)
    # SABnzbd's own repair has added what it found in the same folder, by another id.
    for job in list(queue._NzbQueue__nzo_list):
        if job.work_name == entry["folder"]:
            queue.remove(job.nzo_id)
    folder = os.path.join(drive.folders[0], entry["folder"])
    for path in [folder, *entry["made"]]:
        if os.path.isdir(path):
            shutil.rmtree(path)
    os.mkdir(folder)
    admin = os.path.join(folder, JOB_ADMIN)
    os.mkdir(admin)
    # As SABnzbd tries a download again: it takes these from there.
    save_data(entry["attributes"], ATTRIB_FILE, admin)
    process_single_nzb(entry["filename"], kept.nzb(nzo_id), keep=True, reuse=folder, nzo_id=nzo_id)
    job = queue.get_nzo(nzo_id)
    if not job:
        raise RuntimeError("SABnzbd didn't take it")
    job.reuse = None
    if entry["paused"]:
        job.pause()
    logging.info("Relayarr: %s begins again", job.final_name)


def read_then_begin_again(queue, repair):
    global kept, drive
    drive = Drive([sabnzbd.cfg.download_dir.get_path(), sabnzbd.cfg.complete_dir.get_path()])
    kept = Kept(os.path.join(sabnzbd.cfg.admin_dir.get_path(), "relayarr-kept"))
    if os.path.exists(AGAIN):
        kept.save({nzo_id: {**job, "again": True} for nzo_id, job in kept.jobs.items()})
        os.remove(AGAIN)
    NzbQueue.save, NzbQueue.remove, NzbQueue.remove_multiple = save_and_keep, remove_and_let_go, remove_multiple_and_let_go
    PostProcessor.delete, HistoryDB.add_history_db = remove_finishing_and_let_go, finish
    sabnzbd.postproc.prepare_extraction_path = sabnzbd.directunpacker.prepare_extraction_path = prepare_and_note

    read_queue(queue, repair)
    with HistoryDB() as history:
        history.execute("SELECT nzo_id FROM history")
        finished = {row["nzo_id"] for row in history.cursor.fetchall()}
    here = {job.nzo_id for job in sabnzbd.PostProcessor.history_queue} | set(queue._NzbQueue__nzo_table)
    for nzo_id, entry in list(kept.jobs.items()):
        try:
            if nzo_id in finished:
                kept.let_go(nzo_id)
            elif entry["again"] or nzo_id not in here:
                begin_again(queue, nzo_id, entry)
                # Else the next start does it over.
                if drive.answers():
                    kept.change(nzo_id, again=False, made=[])
        except Exception:
            logging.warning("Relayarr: %s couldn't begin again", entry["folder"], exc_info=True)
    queue.save()
    threading.Thread(target=kept.keep_on, name="relayarr-kept", daemon=True).start()


NzbQueue.read_queue = read_then_begin_again
