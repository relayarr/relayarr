# Begins what SABnzbd was downloading again, when its drive went away while it ran: what was being written then is lost, but
# SABnzbd has it down as done, and would finish with a damaged file. Each download is read again from the NZB SABnzbd keeps
# with it, as SABnzbd itself does after its pre-check (NzbQueue.send_back), so it keeps its id, which Sonarr and Radarr know
# it by, and its place. Run by Relayarr before SABnzbd's own start; it begins them again when RELAYARR_BEGIN_AGAIN is there.
#
# What SABnzbd keeps with a download is on that drive too, and can be lost with it: a drive that's pulled out never gets
# what was written in the last half minute. SABnzbd then forgets the download. So a copy is kept in SABnzbd's own data.
import glob
import gzip
import logging
import os
import shutil
import sys
import zlib

# What starts SABnzbd here (on Windows, this same file does), with its own folder beside it or around it.
runs = os.environ.get("RELAYARR_RUNS")
if runs:
    beside = os.path.dirname(os.path.abspath(runs))
    sys.path[:0] = [beside] + glob.glob(os.path.join(glob.escape(beside), "SABnzbd-*", ""))

import sabnzbd

sabnzbd.FOUNDATION = False  # as Relayarr starts it on a Mac: no icon

from sabnzbd.constants import ATTRIB_FILE, JOB_ADMIN, NZO_FILE
from sabnzbd.decorators import NzbQueueLocker
from sabnzbd.filesystem import get_admin_path, load_data, save_data
from sabnzbd.nzb.object import NzoAttributeSaver
from sabnzbd.nzbparser import process_single_nzb
from sabnzbd.nzbqueue import NzbQueue

read_queue = NzbQueue.read_queue
save_queue = NzbQueue.save


def kept():
    """Where the copies are: a folder for each download, named as its own."""
    return os.path.join(sabnzbd.cfg.admin_dir.get_path(), "relayarr-kept")


def keep(job):
    folder = os.path.join(kept(), job.work_name)
    os.makedirs(folder, exist_ok=True)
    for nzb in glob.glob(os.path.join(glob.escape(job.admin_path), "*.gz")):
        copy = os.path.join(folder, os.path.basename(nzb))
        if not os.path.exists(copy):
            shutil.copyfile(nzb, copy)
    save_data({name: getattr(job, name) for name in NzoAttributeSaver}, ATTRIB_FILE, folder)
    save_data(job, NZO_FILE, folder)


@NzbQueueLocker
def save_and_keep(queue, save_nzo=None):
    save_queue(queue, save_nzo)
    try:
        # One whose NZB is still to come (futuretype) is in SABnzbd's own data already.
        jobs = [job for job in queue._NzbQueue__nzo_list if not job.futuretype and not job.removed_from_queue]
        for job in jobs:
            if save_nzo is None or job is save_nzo:
                keep(job)
        names = {job.work_name for job in jobs}
        for name in os.listdir(kept()) if os.path.isdir(kept()) else []:
            if name not in names:
                shutil.rmtree(os.path.join(kept(), name))
    except Exception:
        logging.warning("Relayarr: what SABnzbd keeps with its downloads couldn't be copied", exc_info=True)


def is_whole(folder, name):
    if not name.endswith(".gz"):
        return load_data(name, folder, remove=False, silent=True) is not None
    try:
        with gzip.open(os.path.join(folder, name)) as nzb:
            size = 0
            while read := nzb.read(1 << 20):
                size += len(read)
        return size > 0  # an empty file reads as one with nothing in it, not as a broken one
    except (OSError, EOFError, zlib.error):
        return False


def put_back():
    """What the drive lost of what SABnzbd keeps with its downloads."""
    for work_name in os.listdir(kept()) if os.path.isdir(kept()) else []:
        try:
            folder = get_admin_path(work_name, False)
            os.makedirs(folder, exist_ok=True)
            for name in os.listdir(os.path.join(kept(), work_name)):
                if not is_whole(folder, name):
                    shutil.copyfile(os.path.join(kept(), work_name, name), os.path.join(folder, name))
                    logging.info("Relayarr: put back %s of %s, lost with its drive", name, work_name)
        except Exception:
            logging.warning("Relayarr: what was lost of %s couldn't be put back", work_name, exc_info=True)


def begin_again(queue, job):
    saved = glob.glob(os.path.join(glob.escape(job.admin_path), "*.gz"))
    if not saved:
        return  # its NZB is still to come, so none of it is here
    for name in os.listdir(job.download_path):
        if name != JOB_ADMIN:
            path = os.path.join(job.download_path, name)
            shutil.rmtree(path) if os.path.isdir(path) else os.remove(path)
    process_single_nzb(job.filename, saved[0], keep=True, reuse=job.download_path, nzo_id=job.nzo_id)
    again = queue.get_nzo(job.nzo_id)
    if again:
        again.reuse = None
    logging.info("Relayarr: %s begins again, as its drive was away", job.final_name)


def read_then_begin_again(queue, repair):
    if not os.path.exists(os.environ["RELAYARR_BEGIN_AGAIN"]):
        return read_queue(queue, repair)
    put_back()
    read_queue(queue, repair)
    for job in [queue.get_nzo(slot) for slot in list(queue._NzbQueue__nzo_table)]:
        try:
            begin_again(queue, job)
        except Exception:
            logging.warning("Relayarr: %s couldn't begin again", job.final_name, exc_info=True)
    queue.save()
    os.remove(os.environ["RELAYARR_BEGIN_AGAIN"])


NzbQueue.read_queue = read_then_begin_again
NzbQueue.save = save_and_keep
