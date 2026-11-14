#!/usr/bin/python
"""A persistent host-Registry peer of the real frontend, never a backend or consent source."""
import hashlib
import json
import os
import re
import sys
import threading
from urllib.parse import unquote_to_bytes, urlsplit

import dbus
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

DBusGMainLoop(set_as_default=True)
bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
loop = GLib.MainLoop()
frontend = "org.freedesktop.portal.Desktop"
root = "/org/freedesktop/portal/desktop"
broker = "org.freedesktop.DBus"
watches = {}
requests = {}
matches = []
registered = False


def emit(value):
    print(json.dumps(value, ensure_ascii=True), flush=True)


def failed(command, error):
    emit({"event": "error", "id": command.get("id"), "op": command.get("op"),
          "error": error.get_dbus_name() if isinstance(error, dbus.DBusException) else type(error).__name__,
          "message": str(error)})


def owner_of(name):
    try:
        return str(bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetNameOwner", "s", (name,)))
    except dbus.DBusException as error:
        if error.get_dbus_name() == "org.freedesktop.DBus.Error.NameHasNoOwner":
            return None
        raise


def publish_owner(token, owner):
    watch = watches.pop(token, None)
    if watch is None:
        return
    GLib.source_remove(watch["timeout"])
    pid = bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetConnectionUnixProcessID", "s", (owner,))
    bus.call_blocking(owner, watch["path"], "org.freedesktop.DBus.Peer", "Ping", "", (), timeout=30)
    emit({"event": "owner", "id": token, "name": watch["name"], "owner": owner, "pid": int(pid)})


def name_changed(name, previous, owner):
    if owner:
        for token, watch in list(watches.items()):
            if str(name) == watch["name"]:
                try:
                    publish_owner(token, str(owner))
                except Exception as error:
                    failed({"op": "watch", "id": token}, error)


matches.append(bus.add_signal_receiver(name_changed, signal_name="NameOwnerChanged", dbus_interface=broker,
                                       bus_name=broker, path="/org/freedesktop/DBus"))


def request(command):
    if not registered:
        raise ValueError("Registry.Register must precede all portal requests")
    token = command["id"]
    if not re.fullmatch(r"[A-Za-z0-9_]+", token) or token in requests:
        raise ValueError("A request token must be a fresh object-path element")
    owner = owner_of(frontend)
    if owner is None:
        raise ValueError("The owned official frontend has disappeared")
    sender = bus.get_unique_name()[1:].replace(".", "_")
    path = root + "/request/" + sender + "/" + token
    record = {"handle": path, "responses": 0, "terminal": 0, "method_returned": False}
    requests[token] = record
    uri = command["uri"]
    source = urlsplit(uri)
    if source.scheme != "file" or source.netloc or source.query or source.fragment:
        raise ValueError("This fixture sends an actual local image URI")
    with open(unquote_to_bytes(source.path), "rb") as image:
        digest = hashlib.sha256(image.read()).hexdigest()

    def response(code, results):
        try:
            record["responses"] += 1
            record["terminal"] += 1
            if record["terminal"] != 1:
                raise ValueError("Duplicate wallpaper completion for " + token)
            if results:
                raise ValueError("Wallpaper must return an empty frontend results dictionary")
            emit({"event": "result", "id": token, "handle": path, "kind": "response", "response": int(code),
                  "results": {}, "method_returned": record["method_returned"]})
        except Exception as error:
            failed(command, error)

    # The match is installed synchronously on this long-lived connection before invoking the frontend.
    matches.append(bus.add_signal_receiver(response, signal_name="Response", dbus_interface="org.freedesktop.portal.Request",
                                           bus_name=owner, path=path))

    def sent(handle):
        if str(handle) != path:
            failed(command, ValueError("Returned handle differs from the pre-subscribed request path"))
        else:
            record["method_returned"] = True

    def rejected(error):
        record["terminal"] += 1
        if record["terminal"] != 1:
            failed(command, ValueError("Duplicate wallpaper completion for " + token))
            return
        emit({"event": "result", "id": token, "handle": path, "kind": "method-error",
              "error": error.get_dbus_name(), "message": str(error)})

    options = dbus.Dictionary({"handle_token": dbus.String(token),
                               "show-preview": dbus.Boolean(command.get("show_preview", True)),
                               "set-on": dbus.String(command.get("set_on", "background"))}, signature="sv")
    emit({"event": "request", "id": token, "handle": path, "uri": uri, "sha256": digest})
    # SetWallpaperURI, not a direct impl call or an in-process preference mutation.
    bus.call_async(owner, root, "org.freedesktop.portal.Wallpaper", "SetWallpaperURI", "ssa{sv}",
                   (command.get("parent", ""), uri, options), reply_handler=sent, error_handler=rejected, timeout=30)


def handle(command):
    global registered
    try:
        operation = command["op"]
        if operation == "assert-unowned":
            existing = {name: owner_of(name) for name in command["names"]}
            if any(existing.values()):
                raise ValueError("Refusing existing owners on the private bus: " + repr(existing))
            emit({"event": "unowned", "id": command["id"]})
        elif operation == "watch":
            token = command["id"]
            if token in watches:
                raise ValueError("Duplicate name watch")

            def timeout():
                watches.pop(token, None)
                failed(command, TimeoutError("Name did not appear: " + command["name"]))
                return GLib.SOURCE_REMOVE

            watches[token] = {"name": command["name"], "path": command["path"],
                              "timeout": GLib.timeout_add_seconds(30, timeout)}
            emit({"event": "watching", "id": token})
            owner = owner_of(command["name"])
            if owner:
                publish_owner(token, owner)
        elif operation == "register":
            if registered:
                raise ValueError("A host Registry connection may register only once")
            bus.call_blocking(frontend, root, "org.freedesktop.host.portal.Registry", "Register", "sa{sv}",
                              (command["app_id"], dbus.Dictionary({}, signature="sv")), timeout=30)
            registered = True
            version = bus.call_blocking(frontend, root, "org.freedesktop.DBus.Properties", "Get", "ss",
                                        ("org.freedesktop.portal.Wallpaper", "version"), timeout=30)
            emit({"event": "registered", "id": command["id"], "app_id": command["app_id"],
                  "owner": bus.get_unique_name(), "wallpaper_version": int(version), "registry_is_sandbox_proof": False})
        elif operation == "request":
            request(command)
        elif operation == "audit":
            names = [str(name) for name in bus.list_names()]
            foreign = [name for name in names if name.startswith("org.freedesktop.impl.portal.desktop.") and
                       name != "org.freedesktop.impl.portal.desktop.kons"]
            if foreign:
                raise ValueError("A foreign backend acquired an isolated-bus name: " + repr(foreign))
            if any(record["terminal"] != 1 for record in requests.values()):
                raise ValueError("Each request must have exactly one completion: " + repr(requests))
            emit({"event": "audit", "id": command["id"], "requests": requests, "names": names,
                  "registry_is_sandbox_proof": False})
        elif operation == "quit":
            loop.quit()
        else:
            raise ValueError("Unknown fixture operation: " + operation)
    except Exception as error:
        failed(command, error)
    return GLib.SOURCE_REMOVE


def read_commands():
    try:
        for line in sys.stdin:
            GLib.idle_add(handle, json.loads(line))
    except Exception as error:
        GLib.idle_add(failed, {"op": "stdin"}, error)
    finally:
        GLib.idle_add(loop.quit)


threading.Thread(target=read_commands, daemon=True, name="wallpaper-fixture-stdin").start()
emit({"event": "ready", "pid": os.getpid(), "owner": bus.get_unique_name()})
try:
    loop.run()
finally:
    for watch in watches.values():
        GLib.source_remove(watch["timeout"])
    for match in matches:
        match.remove()
    bus.close()
