#!/usr/bin/python
"""A persistent host-Registry client of the official frontend, plus a legacy peer.

Registry registration identifies a host application; it is not sandbox evidence.
All notification actions in this fixture originate in native shell pointer input.
"""
import errno
import fcntl
import json
import os
import struct
import sys
import threading
import zlib

from gi.repository import Gio, GLib

FRONTEND = "org.freedesktop.portal.Desktop"
ROOT = "/org/freedesktop/portal/desktop"
NOTIFICATION = "org.freedesktop.portal.Notification"
LEGACY = "org.freedesktop.Notifications"
BROKER = "org.freedesktop.DBus"
BROKER_PATH = "/org/freedesktop/DBus"
connection = Gio.DBusConnection.new_for_address_sync(
    os.environ["DBUS_SESSION_BUS_ADDRESS"],
    Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
    None, None)
loop = GLib.MainLoop()
subscriptions = []
watches = {}
registered = False
portal_actions = []
legacy_actions = []
legacy_closed = []


def emit(value):
    print(json.dumps(value, ensure_ascii=True), flush=True)


def failed(command, error):
    emit({"event": "error", "id": command.get("id"), "op": command.get("op"),
          "error": Gio.DBusError.get_remote_error(error) if isinstance(error, GLib.Error) else type(error).__name__,
          "message": str(error)})


def call(destination, path, interface, method, signature=None, values=(), auto_start=False):
    return connection.call_sync(destination, path, interface, method,
                                GLib.Variant(signature, values) if signature else None,
                                None, Gio.DBusCallFlags.NONE if auto_start else Gio.DBusCallFlags.NO_AUTO_START,
                                30000, None)


def owner_of(name):
    try:
        return call(BROKER, BROKER_PATH, BROKER, "GetNameOwner", "(s)", (name,)).unpack()[0]
    except GLib.Error as error:
        if Gio.DBusError.get_remote_error(error) == "org.freedesktop.DBus.Error.NameHasNoOwner":
            return None
        raise


def normalize(value):
    if isinstance(value, GLib.Variant):
        return normalize(value.unpack())
    if isinstance(value, dict):
        return {str(key): normalize(item) for key, item in value.items()}
    if isinstance(value, (tuple, list)):
        return [normalize(item) for item in value]
    return value


def typed(value):
    return {"signature": value.get_type_string(), "value": normalize(value.unpack())}


def target(value):
    signature = value["signature"]
    data = value["value"]
    if signature.startswith("("):
        data = tuple(data)
    elif signature == "a{sv}":
        data = {key: target(item) for key, item in data.items()}
    return GLib.Variant(signature, data)


def snapshot(command):
    # Roundtrips reach both real services before the idle callback drains already-queued signals.
    for name, path in ((FRONTEND, ROOT), (LEGACY, "/org/freedesktop/Notifications")):
        owner = owner_of(name)
        if owner:
            call(owner, path, "org.freedesktop.DBus.Peer", "Ping")
    GLib.idle_add(lambda: (emit({"event": "snapshot", "id": command["id"],
                                "portal_actions": list(portal_actions), "legacy_actions": list(legacy_actions),
                                "legacy_closed": list(legacy_closed), "registry_is_sandbox_proof": False}),
                          GLib.SOURCE_REMOVE)[1])


def portal_action(bus, sender, path, interface, signal, parameters, unused):
    try:
        if sender != owner_of(FRONTEND) or parameters.get_type_string() != "(ssav)":
            raise ValueError("Action did not traverse the official public frontend")
        values = parameters.get_child_value(2)
        event = {"event": "portal-action", "id": parameters.get_child_value(0).unpack(),
                 "action": parameters.get_child_value(1).unpack(), "sender": sender,
                 "interface": interface, "signature": parameters.get_type_string(),
                 "parameters": [typed(values.get_child_value(index).get_variant()) for index in range(values.n_children())]}
        portal_actions.append(event)
        emit(event)
    except Exception as error:
        failed({"op": "portal-action"}, error)


def legacy_signal(bus, sender, path, interface, signal, parameters, unused):
    values = parameters.unpack()
    event = {"event": "legacy-action" if signal == "ActionInvoked" else "legacy-closed",
             "id": str(values[0]), "sender": sender, "signature": parameters.get_type_string()}
    event["action" if signal == "ActionInvoked" else "reason"] = normalize(values[1])
    (legacy_actions if signal == "ActionInvoked" else legacy_closed).append(event)
    emit(event)


def publish_owner(token, owner):
    watch = watches.pop(token)
    GLib.source_remove(watch["timeout"])
    pid = call(BROKER, BROKER_PATH, BROKER, "GetConnectionUnixProcessID", "(s)", (owner,)).unpack()[0]
    call(owner, watch["path"], "org.freedesktop.DBus.Peer", "Ping")
    emit({"event": "owner", "id": token, "name": watch["name"], "owner": owner, "pid": pid})


def name_changed(bus, sender, path, interface, signal, parameters, unused):
    name, previous, owner = parameters.unpack()
    if owner:
        for token, watch in list(watches.items()):
            if name == watch["name"]:
                try:
                    publish_owner(token, owner)
                except Exception as error:
                    failed({"op": "watch", "id": token}, error)


subscriptions.append(connection.signal_subscribe(BROKER, BROKER, "NameOwnerChanged", BROKER_PATH,
                                                 None, Gio.DBusSignalFlags.NONE, name_changed, None))


def icon_png():
    # Four unusual opaque quadrants remain distinguishable after native avatar scaling.
    colors = ((241, 31, 179), (17, 221, 233), (247, 211, 23), (53, 71, 229))
    rows = b"".join(b"\0" + b"".join(bytes(colors[(y >= 32) * 2 + (x >= 32)]) for x in range(64)) for y in range(64))

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xffffffff)

    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 64, 64, 8, 2, 0, 0, 0)) +
            chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def open_icon_descriptors(device, inode):
    found = []
    for value in os.listdir("/proc/self/fd"):
        try:
            info = os.fstat(int(value))
            if (info.st_dev, info.st_ino) == (device, inode):
                found.append(int(value))
        except OSError as error:
            if error.errno != errno.EBADF:
                raise
    return found


def close_list(fd_list):
    if fd_list is not None:
        for descriptor in fd_list.steal_fds():
            os.close(descriptor)


def add(command):
    if not registered:
        raise ValueError("Register the real desktop ID before AddNotification")
    notification = {"title": GLib.Variant("s", command["title"]),
                    "body": GLib.Variant("s", command.get("body", "Native notification action verification")),
                    "priority": GLib.Variant("s", "urgent")}
    if "default_action" in command:
        notification["default-action"] = GLib.Variant("s", command["default_action"])
    if "default_target" in command:
        notification["default-action-target"] = target(command["default_target"])
    if "buttons" in command:
        buttons = []
        for raw in command["buttons"]:
            button = {"label": GLib.Variant("s", raw["label"]), "action": GLib.Variant("s", raw["action"])}
            if "target" in raw:
                button["target"] = target(raw["target"])
            if "purpose" in raw:
                button["purpose"] = GLib.Variant("s", raw["purpose"])
            buttons.append(button)
        notification["buttons"] = GLib.Variant("aa{sv}", buttons)
    fd_list = None
    icon_info = None
    output_fds = None
    try:
        if command.get("icon"):
            descriptor = os.memfd_create("kons-notification-native-icon", os.MFD_CLOEXEC | os.MFD_ALLOW_SEALING)
            try:
                image = icon_png()
                with os.fdopen(os.dup(descriptor), "wb", closefd=True) as output:
                    output.write(image)
                os.lseek(descriptor, 0, os.SEEK_SET)
                fcntl.fcntl(descriptor, fcntl.F_ADD_SEALS,
                            fcntl.F_SEAL_SHRINK | fcntl.F_SEAL_GROW | fcntl.F_SEAL_WRITE)
                info = os.fstat(descriptor)
                icon_info = {"device": info.st_dev, "inode": info.st_ino, "bytes": len(image)}
                fd_list = Gio.UnixFDList.new()
                index = fd_list.append(descriptor)
            finally:
                # The original sender FD is gone even before the frontend receives its transport duplicate.
                os.close(descriptor)
            notification["icon"] = GLib.Variant("(sv)", ("file-descriptor", GLib.Variant("h", index)))
        parameters = GLib.Variant("(sa{sv})", (command["notification_id"], notification))
        if fd_list is None:
            call(FRONTEND, ROOT, NOTIFICATION, "AddNotification", "(sa{sv})", (command["notification_id"], notification))
        else:
            reply, output_fds = connection.call_with_unix_fd_list_sync(
                FRONTEND, ROOT, NOTIFICATION, "AddNotification", parameters, None,
                Gio.DBusCallFlags.NO_AUTO_START, 30000, fd_list, None)
            if reply.get_type_string() != "()":
                raise ValueError("Unexpected AddNotification reply signature")
    finally:
        close_list(output_fds)
        close_list(fd_list)
    if icon_info is not None:
        icon_info["sender_open_descriptors"] = open_icon_descriptors(icon_info["device"], icon_info["inode"])
        if icon_info["sender_open_descriptors"]:
            raise ValueError("The sending process still owns its icon memfd")
        icon_info["original_closed_before_call"] = True
    emit({"event": "added", "id": command["id"], "notification_id": command["notification_id"], "icon": icon_info})


def handle(command):
    global registered
    try:
        operation = command["op"]
        if operation == "assert-unowned":
            existing = {name: owner_of(name) for name in command["names"]}
            if any(existing.values()):
                raise ValueError("Refusing existing isolated-bus owners: " + repr(existing))
            emit({"event": "unowned", "id": command["id"]})
        elif operation == "watch":
            token = command["id"]
            if token in watches:
                raise ValueError("Duplicate watch")

            def expired():
                watches.pop(token, None)
                failed(command, TimeoutError("Service did not acquire its name: " + command["name"]))
                return GLib.SOURCE_REMOVE

            watches[token] = {"name": command["name"], "path": command["path"],
                              "timeout": GLib.timeout_add_seconds(30, expired)}
            emit({"event": "watching", "id": token})
            owner = owner_of(command["name"])
            if owner:
                publish_owner(token, owner)
        elif operation == "register":
            if registered:
                raise ValueError("A Registry connection may register only once")
            entry = os.path.join(os.environ["XDG_DATA_HOME"], "applications", command["app_id"] + ".desktop")
            if not os.path.isfile(entry):
                raise ValueError("Install the real fixture desktop ID before Registry registration")
            call(FRONTEND, ROOT, "org.freedesktop.host.portal.Registry", "Register", "(sa{sv})", (command["app_id"], {}))
            registered = True
            frontend_owner = owner_of(FRONTEND)
            subscriptions.append(connection.signal_subscribe(frontend_owner, NOTIFICATION, "ActionInvoked", ROOT,
                                                             None, Gio.DBusSignalFlags.NONE, portal_action, None))
            legacy_owner = owner_of(LEGACY)
            if not legacy_owner:
                raise ValueError("The actual shell's legacy notification service is required")
            for signal in ("ActionInvoked", "NotificationClosed"):
                subscriptions.append(connection.signal_subscribe(legacy_owner, LEGACY, signal,
                                                                 "/org/freedesktop/Notifications", None,
                                                                 Gio.DBusSignalFlags.NONE, legacy_signal, None))
            properties = call(FRONTEND, ROOT, "org.freedesktop.DBus.Properties", "GetAll", "(s)", (NOTIFICATION,)).unpack()[0]
            call(BROKER, BROKER_PATH, BROKER, "GetId")
            emit({"event": "registered", "id": command["id"], "app_id": command["app_id"],
                  "owner": connection.get_unique_name(), "frontend_owner": frontend_owner, "properties": normalize(properties)})
        elif operation == "add":
            add(command)
        elif operation == "remove":
            call(FRONTEND, ROOT, NOTIFICATION, "RemoveNotification", "(s)", (command["notification_id"],))
            emit({"event": "removed", "id": command["id"]})
        elif operation == "legacy-notify":
            reply = call(LEGACY, "/org/freedesktop/Notifications", LEGACY, "Notify", "(susssasa{sv}i)",
                         ("Kons legacy notification fixture", command.get("replaces_id", 0), "", command["title"],
                          "Legacy and portal cards share the real notification host", ["default", "Open legacy", "inspect", "Inspect legacy"],
                          {"urgency": GLib.Variant("y", 2)}, 0))
            emit({"event": "legacy-added", "id": command["id"], "notification_id": reply.unpack()[0]})
        elif operation == "legacy-close":
            call(LEGACY, "/org/freedesktop/Notifications", LEGACY, "CloseNotification", "(u)", (command["notification_id"],))
            emit({"event": "legacy-close-sent", "id": command["id"]})
        elif operation == "owner":
            owner = owner_of(command["name"])
            pid = call(BROKER, BROKER_PATH, BROKER, "GetConnectionUnixProcessID", "(s)", (owner,)).unpack()[0] if owner else None
            emit({"event": "owner-query", "id": command["id"], "name": command["name"], "owner": owner, "pid": pid})
        elif operation == "reload-services":
            call(BROKER, BROKER_PATH, BROKER, "ReloadConfig")
            emit({"event": "services-reloaded", "id": command["id"]})
        elif operation == "snapshot":
            snapshot(command)
        elif operation == "quit":
            emit({"event": "quitting", "id": command["id"]})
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
emit({"event": "ready", "owner": connection.get_unique_name(), "pid": os.getpid()})
try:
    loop.run()
finally:
    for subscription in subscriptions:
        connection.signal_unsubscribe(subscription)
    for watch in watches.values():
        GLib.source_remove(watch["timeout"])
    connection.close_sync(None)
