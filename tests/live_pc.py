#!/usr/bin/python3
"""Plays the phone drawer for tests/live.py, inside the PC container: asks a
phone for its screen, takes the stream and says what comes on it, a JSON line
each. Commands arrive on stdin: ask, stop, and packets for the phone as JSON.

    live_pc.py DEVICE OUT.h264
"""
import json
import socket
import struct
import sys
import threading
import time

from gi.repository import Gio, GLib

device, out = sys.argv[1:3]
bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
stream = None


def say(**what):
    print(json.dumps({"at": round(time.time(), 3), **what}), flush=True)


def call(method):
    return bus.call_with_unix_fd_list_sync(
        "org.wildos.Link", "/org/wildos/Link/Live", "org.wildos.Link.Live", method, GLib.Variant("(s)", (device,)), None,
        Gio.DBusCallFlags.NONE, 10000, None, None)


def exactly(sock, size):
    data = bytearray()
    while len(data) < size:
        more = sock.recv(size - len(data))
        if not more:
            raise EOFError
        data += more
    return bytes(data)


def take():
    global stream
    reply, fds = call("Open")
    stream = socket.socket(fileno=fds.get(reply.unpack()[0]))
    frames = keys = size = 0
    since = time.time()
    with open(out, "wb") as film:
        try:
            while True:
                length, kind = struct.unpack(">IB", exactly(stream, 5))
                body = exactly(stream, length)
                if kind == 1:
                    say(shape=json.loads(body))
                    continue
                film.write(body[9:])
                film.flush()
                if kind == 3:
                    frames += 1
                    keys += body[0] & 1
                    size += length
                    say(frame=frames, key=body[0] & 1, bytes=length)
        except (EOFError, OSError):
            say(over=True, frames=frames, keys=keys, bytes=size, seconds=round(time.time() - since, 1))
    stream = None


def state(_bus, _sender, _path, _interface, _signal, args):
    say(state=args[1])
    if args[1] == "ready":
        threading.Thread(target=take, daemon=True).start()


def commands():
    for line in sys.stdin:
        line = line.strip()
        try:
            if line in ("ask", "stop"):
                call(line.capitalize())
            elif stream:
                stream.sendall(line.encode() + b"\n")
        except (GLib.Error, OSError) as e:
            say(error=str(e))


bus.signal_subscribe("org.wildos.Link", "org.wildos.Link.Live", "StateChanged", "/org/wildos/Link/Live", None, Gio.DBusSignalFlags.NONE, state)
threading.Thread(target=commands, daemon=True).start()
GLib.MainLoop().run()
