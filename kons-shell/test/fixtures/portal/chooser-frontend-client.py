#!/usr/bin/python
"""One host-Registry peer of the official frontend; never a portal backend."""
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
loop = GLib.MainLoop()
frontend = "org.freedesktop.portal.Desktop"
root = "/org/freedesktop/portal/desktop"
broker = "org.freedesktop.DBus"
watches = {}
requests = {}
registered = False
matches = []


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
    raise ValueError("Unrepresentable wire result: " + repr(value))


def inspect_uri(uri):
    parts = urlsplit(str(uri))
    if parts.scheme != "file" or parts.netloc not in ("", "localhost"):
        raise ValueError("FileChooser returned a nonlocal file URI: " + str(uri))
    path = unquote_to_bytes(parts.path)
    result = {"uri": str(uri), "path_bytes": list(path), "exists": os.path.exists(path)}
    if result["exists"]:
        info = os.stat(path)
        result.update({"device": info.st_dev, "inode": info.st_ino, "directory": stat.S_ISDIR(info.st_mode)})
        if stat.S_ISREG(info.st_mode):
            with open(path, "rb") as source:
                result["content_base64"] = base64.b64encode(source.read()).decode("ascii")
    return result


def path_bytes(value):
    return dbus.ByteArray(os.fsencode(value) + b"\0")


def options_for(command):
    options = {"handle_token": dbus.String(command["id"])}
    for name, value in command.get("options", {}).items():
        if name in ("current_folder", "current_file"):
            options[name] = path_bytes(value)
        elif name == "files":
            options[name] = dbus.Array([path_bytes(item) for item in value], signature="ay")
        elif isinstance(value, bool):
            options[name] = dbus.Boolean(value)
        elif isinstance(value, str):
            options[name] = dbus.String(value)
        else:
            raise ValueError("Unsupported frontend fixture option: " + name)
    return dbus.Dictionary(options, signature="sv")


def request(command):
    if not registered:
        raise ValueError("Registry.Register must precede all portal requests")
    token = command["id"]
    if not re.fullmatch(r"[A-Za-z0-9_]+", token) or token in requests:
        raise ValueError("Request token must be a fresh object-path element")
    sender = bus.get_unique_name()[1:].replace(".", "_")
    path = root + "/request/" + sender + "/" + token
    requests[token] = {"handle": path, "responses": 0}
    owner = owner_of(frontend)
    if not owner:
        raise ValueError("The official frontend has no owner")

    def response(code, results):
        try:
            requests[token]["responses"] += 1
            if requests[token]["responses"] != 1:
                raise ValueError("Duplicate Request.Response for " + token)
            values = normalize(results)
            emit({"event": "response", "id": token, "handle": path, "response": int(code), "results": values,
                  "uri_files": [inspect_uri(uri) for uri in results.get("uris", [])] if int(code) == 0 else []})
        except Exception as error:
            failed(command, error)

    # add_signal_receiver installs the match synchronously, before the method is sent.
    matches.append(bus.add_signal_receiver(response, signal_name="Response", dbus_interface="org.freedesktop.portal.Request",
                                           bus_name=owner, path=path))

    def sent(handle):
        if str(handle) != path:
            failed(command, ValueError("Returned request path differs from pre-subscribed path: " + str(handle)))
        else:
            emit({"event": "sent", "id": token, "handle": path})

    method = command["method"]
    if method in ("OpenFile", "SaveFile", "SaveFiles"):
        interface = "org.freedesktop.portal.FileChooser"
        args = (command.get("parent", ""), command.get("title", "Kons native chooser verification"), options_for(command))
    elif method == "OpenURI":
        interface = "org.freedesktop.portal.OpenURI"
        args = (command.get("parent", ""), command["uri"], options_for(command))
    else:
        raise ValueError("Unknown portal request method: " + method)
    # This call returns a handle, not the user's decision. No timeout is attached to the Response signal.
    bus.call_async(owner, root, interface, method, "ssa{sv}", args,
                   reply_handler=sent, error_handler=lambda error: failed(command, error), timeout=30)


def handle(command):
    global registered
    try:
        operation = command["op"]
        if operation == "assert-unowned":
            existing = {name: owner_of(name) for name in command["names"]}
            if any(existing.values()):
                raise ValueError("Refusing pre-existing private-bus portal services: " + repr(existing))
            emit({"event": "unowned", "id": command["id"]})
        elif operation == "watch":
            token = command["id"]
            if token in watches:
                raise ValueError("Duplicate name watch")

            def timeout():
                watches.pop(token, None)
                failed(command, TimeoutError("Name did not appear: " + command["name"]))
                return GLib.SOURCE_REMOVE

            watches[token] = {"name": command["name"], "path": command.get("path", root),
                              "timeout": GLib.timeout_add_seconds(30, timeout)}
            emit({"event": "watching", "id": token})
            owner = owner_of(command["name"])
            if owner:
                publish_owner(token, owner)
        elif operation == "register":
            if registered:
                raise ValueError("A host Registry peer may register only once")
            bus.call_blocking(frontend, root, "org.freedesktop.host.portal.Registry", "Register", "sa{sv}",
                              (command["app_id"], dbus.Dictionary({}, signature="sv")), timeout=30)
            registered = True
            versions = {}
            for interface in ("FileChooser", "OpenURI"):
                versions[interface] = int(bus.call_blocking(frontend, root, "org.freedesktop.DBus.Properties", "Get", "ss",
                                                          ("org.freedesktop.portal." + interface, "version"), timeout=30))
            emit({"event": "registered", "id": command["id"], "app_id": command["app_id"],
                  "owner": bus.get_unique_name(), "versions": versions})
        elif operation == "settings-watch":
            def setting_changed(namespace, key, value):
                emit({"event": "setting-changed", "id": str(key), "namespace": str(namespace), "value": normalize(value)})
            matches.append(bus.add_signal_receiver(setting_changed, signal_name="SettingChanged",
                                                  dbus_interface="org.freedesktop.portal.Settings",
                                                  bus_name=owner_of(frontend), path=root))
            bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetId", "", ())
            emit({"event": "settings-watching", "id": command["id"]})
        elif operation == "settings-read":
            values = bus.call_blocking(frontend, root, "org.freedesktop.portal.Settings", "ReadAll", "as",
                                       (dbus.Array(["org.freedesktop.appearance"], signature="s"),), timeout=30)
            emit({"event": "settings", "id": command["id"], "values": normalize(values)})
        elif operation == "request":
            request(command)
        elif operation == "close":
            path = requests[command["id"]]["handle"]
            bus.call_blocking(frontend, path, "org.freedesktop.portal.Request", "Close", "", (), timeout=30)
            emit({"event": "closed", "id": command["id"]})
        elif operation == "status":
            emit({"event": "status", "id": command["id"], "responses": requests[command["id"]]["responses"]})
        elif operation == "audit":
            names = [str(name) for name in bus.list_names()]
            foreign = [name for name in names if name.startswith("org.freedesktop.impl.portal.desktop.") and
                       name != "org.freedesktop.impl.portal.desktop.kons"]
            if foreign:
                raise ValueError("Foreign backend appeared on isolated bus: " + repr(foreign))
            if any(value["responses"] != 1 for value in requests.values()):
                raise ValueError("Every sent request must have exactly one frontend response: " + repr(requests))
            emit({"event": "audit", "id": command["id"], "names": names,
                  "requests": {token: value["responses"] for token, value in requests.items()}, "registry_is_sandbox_proof": False})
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


threading.Thread(target=read_commands, daemon=True).start()
emit({"event": "ready", "owner": bus.get_unique_name()})
try:
    loop.run()
finally:
    for match in matches:
        match.remove()
    bus.close()
