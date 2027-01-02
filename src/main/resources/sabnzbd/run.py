# SABnzbd's own start, unchanged, after what comes before it in this file.
import os

import sabnzbd

__file__ = os.environ.get("RELAYARR_RUNS") or os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(sabnzbd.__file__))), "SABnzbd.py")
with open(__file__, encoding="utf-8") as source:
    exec(compile(source.read(), __file__, "exec"))
