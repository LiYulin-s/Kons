#!/usr/bin/python
"""Persistent, private-bus Screenshot peer: real impl calls and official frontend requests."""
import base64
import json
import os
import re
import stat
import sys
import threading
from urllib.parse import unquote_to_bytes, urlsplit

import dbus
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib

DBusGMainLoop(set_as_default=True)
bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
stranger = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
loop = GLib.MainLoop()
root = "/org/freedesktop/portal/desktop"
frontend = "org.freedesktop.portal.Desktop"
backend = "org.freedesktop.impl.portal.desktop.kons"
interface = "org.freedesktop.impl.portal.Screenshot"
broker = "org.freedesktop.DBus"
requests = {}
matches = []
watches = {}
registered = False
owns_frontend = False


def emit(value):
    print(json.dumps(value, ensure_ascii=True), flush=True)


def fail(command, error):
    emit({"event": "error", "id": command.get("id"), "op": command.get("op"),
          "error": error.get_dbus_name() if isinstance(error, dbus.DBusException) else type(error).__name__,
          "message": str(error)})


def normalize(value):
    if isinstance(value, (bool, dbus.Boolean)):
        return bool(value)
    if isinstance(value, dict):
        return {str(key): normalize(item) for key, item in value.items()}
    if isinstance(value, (list, tuple, dbus.Array, dbus.Struct)):
        return [normalize(item) for item in value]
    if isinstance(value, str):
        return str(value)
    if isinstance(value, (int, float)):
        return value
    raise ValueError("Unsupported wire result " + repr(value))


def owner_of(name):
    try:
        return str(bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetNameOwner", "s", (name,)))
    except dbus.DBusException as error:
        if error.get_dbus_name() == "org.freedesktop.DBus.Error.NameHasNoOwner":
            return None
        raise


def inspect_uri(value):
    uri = str(value)
    parts = urlsplit(uri)
    if parts.scheme != "file" or parts.netloc not in ("", "localhost"):
        raise ValueError("Screenshot returned a nonlocal URI: " + uri)
    path = unquote_to_bytes(parts.path)
    info = os.stat(path)
    with open(path, "rb") as source:
        encoded = base64.b64encode(source.read()).decode("ascii")
    return {"uri": uri, "mode": stat.S_IMODE(info.st_mode), "png_base64": encoded}


def typed(value):
    if isinstance(value, dict) and "type" in value:
        kind, payload = value["type"], value["value"]
        return {"s": dbus.String, "b": dbus.Boolean, "u": dbus.UInt32, "i": dbus.Int32}[kind](payload)
    if isinstance(value, bool):
        return dbus.Boolean(value)
    if isinstance(value, int):
        return dbus.UInt32(value)
    if isinstance(value, str):
        return dbus.String(value)
    raise ValueError("Unsupported screenshot option " + repr(value))


def options(command, frontend_call=False):
    result = {key: typed(value) for key, value in command.get("options", {}).items()}
    if frontend_call:
        result["handle_token"] = dbus.String(command["id"])
    return dbus.Dictionary(result, signature="sv")


def result(command, path, code, results, mode):
    token = command["id"]
    requests[token]["responses"] += 1
    if requests[token]["responses"] != 1:
        raise ValueError("Duplicate result for " + token)
    values = normalize(results)
    out = {"event": "response", "id": token, "handle": path, "response": int(code), "results": values,
           "mode": mode}
    if int(code) == 0 and "uri" in results:
        out["file"] = inspect_uri(results["uri"])
    if "color" in results:
        color = results["color"]
        if not isinstance(color, dbus.Struct) or len(color) != 3 or not all(isinstance(x, dbus.Double) for x in color):
            raise ValueError("PickColor must return the actual (ddd) struct")
        out["color_signature"] = "(ddd)"
    emit(out)


def request(command, frontend_call):
    token = command["id"]
    if not re.fullmatch(r"[A-Za-z0-9_]+", token) or token in requests:
        raise ValueError("Each request requires a fresh object-path token")
    if frontend_call and not registered:
        raise ValueError("Host Registry registration must precede a frontend request")
    sender = bus.get_unique_name()[1:].replace(".", "_")
    path = root + "/request/" + sender + "/" + token
    requests[token] = {"handle": path, "responses": 0, "frontend": frontend_call}
    connection = stranger if command.get("stranger") else bus
    method = command.get("method", "Screenshot")
    try:
        if frontend_call:
            target = owner_of(frontend)
            if not target:
                raise ValueError("Official frontend is not running")
            matches.append(bus.add_signal_receiver(
                lambda code, values: guarded_result(command, path, code, values, "frontend"),
                signal_name="Response", dbus_interface="org.freedesktop.portal.Request", bus_name=target, path=path))
            connection.call_async(target, root, "org.freedesktop.portal.Screenshot", method, "sa{sv}",
                                  (command.get("parent", ""), options(command, True)),
                                  reply_handler=lambda handle: emit({"event": "sent", "id": token, "handle": str(handle)})
                                  if str(handle) == path else fail(command, ValueError("Unexpected frontend request path")),
                                  error_handler=lambda error: fail(command, error), timeout=30)
        else:
            def backend_error(error):
                emit({"event": "backend-error", "id": token, "error": error.get_dbus_name(), "message": str(error)})
            args = (path, command.get("app_id", "uk.yurin.kons.PortalScreenshotSmoke"), command.get("parent", ""), options(command))
            connection.call_async(backend, root, interface, method, command.get("signature", "ossa{sv}"), args,
                                  reply_handler=lambda code, values: guarded_result(command, path, code, values, "backend"),
                                  error_handler=backend_error, timeout=600)
            emit({"event": "sent", "id": token, "handle": path})
    except Exception:
        requests.pop(token, None)
        raise


def guarded_result(command, path, code, values, mode):
    try:
        result(command, path, code, values, mode)
    except Exception as error:
        fail(command, error)


def publish_owner(token, owner):
    watch = watches.pop(token, None)
    if not watch:
        return
    GLib.source_remove(watch["timeout"])
    pid = bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetConnectionUnixProcessID", "s", (owner,))
    bus.call_blocking(owner, watch["path"], "org.freedesktop.DBus.Peer", "Ping", "", (), timeout=30)
    emit({"event": "owner", "id": token, "owner": owner, "pid": int(pid)})


def changed(name, old, new):
    if new:
        for token, watch in list(watches.items()):
            if str(name) == watch["name"]:
                try:
                    publish_owner(token, str(new))
                except Exception as error:
                    fail({"id": token, "op": "watch"}, error)


matches.append(bus.add_signal_receiver(changed, signal_name="NameOwnerChanged", dbus_interface=broker,
                                       bus_name=broker, path="/org/freedesktop/DBus"))


def handle(command):
    global registered, owns_frontend
    try:
        op = command["op"]
        token = command.get("id")
        if op == "assert-unowned":
            current = {name: owner_of(name) for name in command["names"]}
            if any(current.values()):
                raise ValueError("Refusing pre-existing portal services: " + repr(current))
            emit({"event": "unowned", "id": token})
        elif op == "own-frontend":
            if owner_of(frontend):
                raise ValueError("The private frontend name is already owned")
            if int(bus.request_name(frontend, dbus.bus.NAME_FLAG_DO_NOT_QUEUE)) != dbus.bus.REQUEST_NAME_REPLY_PRIMARY_OWNER:
                raise ValueError("Unable to own isolated protocol-test frontend name")
            owns_frontend = True
            emit({"event": "owned", "id": token})
        elif op == "release-frontend":
            if not owns_frontend:
                raise ValueError("The fixture does not own the frontend name")
            bus.release_name(frontend)
            owns_frontend = False
            emit({"event": "released", "id": token})
        elif op == "inspect":
            xml = bus.call_blocking(backend, root, "org.freedesktop.DBus.Introspectable", "Introspect", "", (), timeout=30)
            props = bus.call_blocking(backend, root, "org.freedesktop.DBus.Properties", "GetAll", "s", (interface,), timeout=30)
            emit({"event": "inspection", "id": token, "xml": str(xml), "properties": normalize(props)})
        elif op in ("backend", "frontend"):
            request(command, op == "frontend")
        elif op == "close":
            entry = requests[token]
            destination = frontend if entry["frontend"] else backend
            close_interface = "org.freedesktop.portal.Request" if entry["frontend"] else "org.freedesktop.impl.portal.Request"
            bus.call_blocking(destination, entry["handle"], close_interface, "Close", "", (), timeout=30)
            emit({"event": "closed", "id": token})
        elif op == "watch":
            def timeout():
                watches.pop(token, None)
                fail(command, TimeoutError("No owner for " + command["name"]))
                return GLib.SOURCE_REMOVE
            watches[token] = {"name": command["name"], "path": command.get("path", root),
                              "timeout": GLib.timeout_add_seconds(30, timeout)}
            emit({"event": "watching", "id": token})
            current = owner_of(command["name"])
            if current:
                publish_owner(token, current)
        elif op == "register":
            if registered or owns_frontend:
                raise ValueError("Exactly one host Registry registration is allowed, against the official frontend")
            bus.call_blocking(frontend, root, "org.freedesktop.host.portal.Registry", "Register", "sa{sv}",
                              (command["app_id"], dbus.Dictionary({}, signature="sv")), timeout=30)
            registered = True
            emit({"event": "registered", "id": token})
        elif op == "status":
            emit({"event": "status", "id": token, "responses": requests[token]["responses"]})
        elif op == "quit":
            loop.quit()
        else:
            raise ValueError("Unknown fixture operation " + op)
    except Exception as error:
        fail(command, error)
    return GLib.SOURCE_REMOVE


def read_commands():
    try:
        for line in sys.stdin:
            GLib.idle_add(handle, json.loads(line))
    except Exception as error:
        GLib.idle_add(fail, {"op": "stdin"}, error)
    finally:
        GLib.idle_add(loop.quit)


threading.Thread(target=read_commands, daemon=True).start()
emit({"event": "ready", "owner": bus.get_unique_name(), "stranger": stranger.get_unique_name()})
try:
    loop.run()
finally:
    for match in matches:
        match.remove()
    stranger.close()
    bus.close()
