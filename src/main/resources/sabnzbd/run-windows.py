# Starts SABnzbd as it starts on Linux, whatever other SABnzbd the person has on this PC. Run itself on Windows, SABnzbd.py
# looks in the person's registry for one that's running already, hands over to it and ends; and writes its own address there,
# over theirs. This one neither looks there nor writes there, and runs unchanged. Written by Relayarr as it starts it.
import sabnzbd
import sabnzbd.utils.apireg as registry


def nothing(*args, **kwargs):
    return None


registry.get_connection_info = nothing
registry.set_connection_info = nothing
registry.del_connection_info = nothing
sabnzbd.del_connection_info = nothing
