#!/usr/bin/python
"""Private-bus impl client for native parenting/input tests, never a desktop backend."""
import json
import os
import sys
import threading

import dbus
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

DBusGMainLoop(set_as_default=True)
bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
name_result = bus.request_name("org.freedesktop.portal.Desktop", dbus.bus.NAME_FLAG_DO_NOT_QUEUE)
if name_result != dbus.bus.REQUEST_NAME_REPLY_PRIMARY_OWNER:
    raise RuntimeError("Refusing an existing portal frontend owner")
backend = "org.freedesktop.impl.portal.desktop.kons"
root = "/org/freedesktop/portal/desktop"
loop = GLib.MainLoop()


def emit(value):
    print(json.dumps(value), flush=True)


def handle(command):
    token = command["id"]
    path = "/org/freedesktop/portal/desktop/request/native_smoke/" + token
    try:
        if command["op"] == "access":
            options = dbus.Dictionary({"modal": dbus.Boolean(command.get("modal", True))}, signature="sv")
            bus.call_async(
                backend, root, "org.freedesktop.impl.portal.Access", "AccessDialog", "osssssa{sv}",
                (dbus.ObjectPath(path), "uk.yurin.kons.PortalSmokeA", command.get("parent", ""),
                 "Native portal authorization", "A real compositor request", "Confirm only the requested operation.", options),
                reply_handler=lambda response, results: emit({"event": "response", "id": token, "response": int(response)}),
                error_handler=lambda error: emit({"event": "error", "id": token, "error": error.get_dbus_name(), "message": str(error)}),
                timeout=2147483.647,  # libdbus DBUS_TIMEOUT_INFINITE, expressed in seconds
            )
            bus.call_blocking(backend, root, "org.freedesktop.DBus.Peer", "Ping", "", ())
            emit({"event": "sent", "id": token, "handle": path})
        elif command["op"] == "close":
            bus.call_blocking(backend, path, "org.freedesktop.impl.portal.Request", "Close", "", ())
            emit({"event": "closed", "id": token})
        elif command["op"] == "quit":
            loop.quit()
        else:
            raise ValueError("Unknown fixture operation")
    except Exception as error:
        emit({"event": "error", "id": token, "message": str(error)})
    return GLib.SOURCE_REMOVE


def read_commands():
    for line in sys.stdin:
        GLib.idle_add(handle, json.loads(line))
    GLib.idle_add(loop.quit)


threading.Thread(target=read_commands, daemon=True).start()
emit({"event": "ready", "owner": bus.get_unique_name()})
try:
    loop.run()
finally:
    bus.close()
