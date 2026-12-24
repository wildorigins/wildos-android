# Sends a file to a paired device, as Files does: sendfile.py DEVICE PATH
import json, os, sys
from gi.repository import Gio, GLib

device, path = sys.argv[1:]
fds = Gio.UnixFDList.new()
handle = fds.append(os.open(path, os.O_RDONLY))
Gio.bus_get_sync(Gio.BusType.SESSION).call_with_unix_fd_list_sync(
    "org.wildos.Link", "/org/wildos/Link", "org.wildos.Link", "SendPayload",
    GLib.Variant("(ssshx)", (device, "kdeconnect.share.request", json.dumps({"filename": os.path.basename(path)}), handle, os.path.getsize(path))),
    None, Gio.DBusCallFlags.NONE, -1, fds, None)
