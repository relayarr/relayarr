# Starts SABnzbd as it starts on Linux, whatever other SABnzbd the person has on this PC. Run itself on Windows, SABnzbd.py
# looks in the person's registry for one that's running already, hands over to it and ends; and writes its own address there,
# over theirs. This one neither looks there nor writes there, and runs unchanged. Written by Relayarr as it starts it.
import os

import sabnzbd
import sabnzbd.utils.apireg as registry


def nothing(*args, **kwargs):
    return None


registry.get_connection_info = nothing
registry.set_connection_info = nothing
registry.del_connection_info = nothing
sabnzbd.del_connection_info = nothing

__file__ = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(sabnzbd.__file__))), "SABnzbd.py")
with open(__file__, encoding="utf-8") as source:
    exec(compile(source.read(), __file__, "exec"))
