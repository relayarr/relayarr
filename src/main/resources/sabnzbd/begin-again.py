# Begins what SABnzbd was downloading again, as its drive went away while it ran: what was being written then is lost, but
# SABnzbd has it down as done, and would finish with a damaged file. Each download is read again from the NZB SABnzbd keeps
# with it, as SABnzbd itself does after its pre-check (NzbQueue.send_back), so it keeps its id, which Sonarr and Radarr know
# it by, and its place. Run by Relayarr for SABnzbd's first start after that, before SABnzbd's own.
import glob
import logging
import os
import shutil
import sys

# What starts SABnzbd here (on Windows, this same file does), with its own folder beside it or around it.
runs = os.environ.get("RELAYARR_RUNS")
if runs:
    beside = os.path.dirname(os.path.abspath(runs))
    sys.path[:0] = [beside] + glob.glob(os.path.join(glob.escape(beside), "SABnzbd-*", ""))

import sabnzbd

sabnzbd.FOUNDATION = False  # as Relayarr starts it on a Mac: no icon

from sabnzbd.constants import JOB_ADMIN
from sabnzbd.nzbparser import process_single_nzb
from sabnzbd.nzbqueue import NzbQueue

read_queue = NzbQueue.read_queue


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
    read_queue(queue, repair)
    for job in [queue.get_nzo(slot) for slot in list(queue._NzbQueue__nzo_table)]:
        try:
            begin_again(queue, job)
        except Exception:
            logging.warning("Relayarr: %s couldn't begin again", job.final_name, exc_info=True)
    queue.save()
    os.remove(os.environ["RELAYARR_BEGIN_AGAIN"])


NzbQueue.read_queue = read_then_begin_again
