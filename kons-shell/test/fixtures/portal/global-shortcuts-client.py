#!/usr/bin/python
"""One real Registry-registered frontend peer; retains its requests, sessions and signals."""
import json
import os
import re
import sys
import threading

import dbus
from dbus.mainloop.glib import DBusGMainLoop
from dbus.lowlevel import SignalMessage
from gi.repository import GLib

DBusGMainLoop(set_as_default=True)
bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
loop = GLib.MainLoop()
frontend = "org.freedesktop.portal.Desktop"
backend = "org.freedesktop.impl.portal.desktop.kons"
root = "/org/freedesktop/portal/desktop"
interface = "org.freedesktop.portal.GlobalShortcuts"
broker = "org.freedesktop.DBus"
registered = False
owner = None
backend_owner = None
monitor_bus = None
matches = []
requests = {}
sessions = {}
watches = {}
activations = []
frontend_events = []
backend_activations = []
backend_events = []


def emit(value):
    print(json.dumps(value, ensure_ascii=True), flush=True)


def failed(command, error):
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
        return int(value) if isinstance(value, int) else float(value)
    raise ValueError("Unrepresentable portal value: " + repr(value))


def owner_of(name):
    try:
        return str(bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetNameOwner", "s", (name,)))
    except dbus.DBusException as error:
        if error.get_dbus_name() == "org.freedesktop.DBus.Error.NameHasNoOwner":
            return None
        raise


def watched(token, current):
    watch = watches.pop(token, None)
    if watch is None:
        return
    GLib.source_remove(watch["timeout"])
    pid = int(bus.call_blocking(broker, "/org/freedesktop/DBus", broker, "GetConnectionUnixProcessID", "s", (current,)))
    bus.call_blocking(current, watch["path"], "org.freedesktop.DBus.Peer", "Ping", "", (), timeout=30)
    emit({"event": "owner", "id": token, "owner": current, "pid": pid})


def name_changed(name, previous, current):
    if current:
        for token, watch in list(watches.items()):
            if str(name) == watch["name"]:
                try:
                    watched(token, str(current))
                except Exception as error:
                    failed({"op": "watch", "id": token}, error)


matches.append(bus.add_signal_receiver(name_changed, signal_name="NameOwnerChanged", dbus_interface=broker,
                                       bus_name=broker, path="/org/freedesktop/DBus"))


def activated(active, session, shortcut, timestamp, options):
    event = {"event": "activated" if active else "deactivated", "session": str(session), "shortcut": str(shortcut),
             "timestamp": int(timestamp), "options": normalize(options), "sequence": len(activations) + 1,
             "wire_sequence": len(frontend_events) + 1}
    activations.append(event)
    frontend_events.append(event)
    emit(event)


def session_closed(token, session, details):
    event = {"event": "session_closed", "id": token, "session": session,
             "details": normalize(details), "wire_sequence": len(frontend_events) + 1}
    frontend_events.append(event)
    emit(event)


def observe_backend(connection, message):
    if not isinstance(message, SignalMessage) or message.get_sender() != backend_owner:
        return
    try:
        member = message.get_member()
        event = {"sender": str(message.get_sender()), "destination": message.get_destination(),
                 "signature": str(message.get_signature()), "wire_sequence": len(backend_events) + 1}
        if message.get_interface() == "org.freedesktop.impl.portal.GlobalShortcuts" and member in ("Activated", "Deactivated"):
            session, shortcut, timestamp, options = message.get_args_list()
            event.update({"event": "backend-" + member.lower(), "session": str(session), "shortcut": str(shortcut),
                          "timestamp": int(timestamp), "options": normalize(options), "sequence": len(backend_activations) + 1})
            backend_activations.append(event)
        elif message.get_interface() == "org.freedesktop.impl.portal.Session" and member == "Closed":
            if message.get_args_list():
                raise ValueError("The backend Closed signal must have no arguments")
            event.update({"event": "backend-session-closed", "session": str(message.get_path()),
                          "id": str(message.get_path()).rsplit("/", 1)[-1]})
        else:
            return
        backend_events.append(event)
        emit(event)
    except Exception as error:
        failed({"op": "backend-monitor"}, error)


def monitor_backend():
    global backend_owner, monitor_bus
    backend_owner = owner_of(backend)
    if backend_owner is None:
        raise ValueError("The Kons backend is not running")
    monitor_bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
    monitor_bus.add_message_filter(observe_backend)
    rules = ["type='signal',sender='" + backend_owner + "',interface='" + name + "'"
             for name in ("org.freedesktop.impl.portal.GlobalShortcuts", "org.freedesktop.impl.portal.Session")]
    # An independent broker monitor observes the real destination=frontend backend traffic.
    # It never owns a portal name, replies to a call, or forwards/synthesizes a signal.
    monitor_bus.call_blocking(broker, "/org/freedesktop/DBus", "org.freedesktop.DBus.Monitoring", "BecomeMonitor",
                              "asu", (dbus.Array(rules, signature="s"), dbus.UInt32(0)), timeout=30)


def request(command):
    if not registered:
        raise ValueError("Register this connection before any portal method")
    token = command["id"]
    if not re.fullmatch(r"[A-Za-z0-9_]+", token) or token in requests:
        raise ValueError("Every request needs a fresh valid handle token")
    sender = bus.get_unique_name()[1:].replace(".", "_")
    path = root + "/request/" + sender + "/" + token
    requests[token] = {"path": path, "responses": 0}
    method = command["method"]
    options = dbus.Dictionary({"handle_token": dbus.String(token)}, signature="sv")
    if method == "CreateSession":
        session_token = command["session"]
        if not re.fullmatch(r"[A-Za-z0-9_]+", session_token) or session_token in sessions:
            raise ValueError("Session tokens must be fresh valid path elements")
        session = root + "/session/" + sender + "/" + session_token
        sessions[session_token] = session
        options["session_handle_token"] = dbus.String(session_token)
        matches.append(bus.add_signal_receiver(
            lambda details: session_closed(session_token, session, details),
            signal_name="Closed", dbus_interface="org.freedesktop.portal.Session", bus_name=owner, path=session))
        signature, arguments = "a{sv}", (options,)
    elif method == "BindShortcuts":
        definitions = []
        for shortcut in command["shortcuts"]:
            properties = {"description": dbus.String(shortcut["description"])}
            if "preferred_trigger" in shortcut:
                properties["preferred_trigger"] = dbus.String(shortcut["preferred_trigger"])
            definitions.append(dbus.Struct((dbus.String(shortcut["id"]), dbus.Dictionary(properties, signature="sv")), signature="sa{sv}"))
        signature = "oa(sa{sv})sa{sv}"
        arguments = (dbus.ObjectPath(sessions[command["session"]]), dbus.Array(definitions, signature="(sa{sv})"), command.get("parent", ""), options)
    elif method == "ListShortcuts":
        signature, arguments = "oa{sv}", (dbus.ObjectPath(sessions[command["session"]]), options)
    else:
        raise ValueError("Unknown shortcut request method")

    def response(code, results):
        try:
            requests[token]["responses"] += 1
            if requests[token]["responses"] != 1:
                raise ValueError("Duplicate Response for " + token)
            if method == "CreateSession" and int(code) == 0 and str(results["session_handle"]) != session:
                raise ValueError("Session path differs from pre-subscribed path")
            emit({"event": "response", "id": token, "handle": path, "response": int(code), "results": normalize(results)})
        except Exception as error:
            failed(command, error)

    matches.append(bus.add_signal_receiver(response, signal_name="Response", dbus_interface="org.freedesktop.portal.Request", bus_name=owner, path=path))

    def sent(handle):
        if str(handle) != path:
            failed(command, ValueError("Frontend changed the predicted Request path"))
        else:
            emit({"event": "sent", "id": token, "handle": path})

    bus.call_async(owner, root, interface, method, signature, arguments,
                   reply_handler=sent, error_handler=lambda error: failed(command, error), timeout=30)


def handle(command):
    global registered, owner
    try:
        operation = command["op"]
        if operation == "assert-unowned":
            existing = {name: owner_of(name) for name in command["names"]}
            if any(existing.values()):
                raise ValueError("Refusing pre-existing service owners: " + repr(existing))
            emit({"event": "unowned", "id": command["id"]})
        elif operation == "watch":
            token = command["id"]
            if token in watches:
                raise ValueError("Duplicate owner watch")
            def timeout():
                watches.pop(token, None)
                failed(command, TimeoutError("Expected service owner did not appear"))
                return GLib.SOURCE_REMOVE
            watches[token] = {"name": command["name"], "path": command.get("path", root),
                              "timeout": GLib.timeout_add_seconds(30, timeout)}
            emit({"event": "watching", "id": token})
            current = owner_of(command["name"])
            if current:
                watched(token, current)
        elif operation == "register":
            if registered:
                raise ValueError("Registry registration is once per connection")
            owner = owner_of(frontend)
            if owner is None:
                raise ValueError("The official frontend is not running")
            bus.call_blocking(owner, root, "org.freedesktop.host.portal.Registry", "Register", "sa{sv}",
                              (command["app_id"], dbus.Dictionary({}, signature="sv")), timeout=30)
            matches.append(bus.add_signal_receiver(lambda *args: activated(True, *args), signal_name="Activated", dbus_interface=interface, bus_name=owner, path=root))
            matches.append(bus.add_signal_receiver(lambda *args: activated(False, *args), signal_name="Deactivated", dbus_interface=interface, bus_name=owner, path=root))
            matches.append(bus.add_signal_receiver(lambda session, shortcuts: emit({"event": "changed", "session": str(session), "shortcuts": normalize(shortcuts)}),
                                                   signal_name="ShortcutsChanged", dbus_interface=interface, bus_name=owner, path=root))
            monitor_backend()
            registered = True
            emit({"event": "registered", "id": command["id"], "owner": bus.get_unique_name(),
                  "frontend_owner": owner, "backend_owner": backend_owner})
        elif operation == "request":
            request(command)
        elif operation == "configure":
            bus.call_async(owner, root, interface, "ConfigureShortcuts", "osa{sv}",
                           (dbus.ObjectPath(sessions[command["session"]]), command.get("parent", ""), dbus.Dictionary({}, signature="sv")),
                           reply_handler=lambda: emit({"event": "configured", "id": command["id"]}), error_handler=lambda error: failed(command, error), timeout=2147483.647)
        elif operation == "close-session":
            bus.call_blocking(owner, sessions[command["session"]], "org.freedesktop.portal.Session", "Close", "", (), timeout=30)
            emit({"event": "closed", "id": command["id"]})
        elif operation == "close-request":
            bus.call_blocking(owner, requests[command["id"]]["path"], "org.freedesktop.portal.Request", "Close", "", (), timeout=30)
            emit({"event": "closed", "id": command["id"]})
        elif operation == "status":
            bus.call_blocking(owner, root, "org.freedesktop.DBus.Peer", "Ping", "", (), timeout=30)
            emit({"event": "status", "id": command["id"], "activations": activations, "frontend_events": frontend_events,
                  "backend_activations": backend_activations, "backend_events": backend_events,
                  "responses": {token: value["responses"] for token, value in requests.items()}})
        elif operation == "quit":
            loop.quit()
        else:
            raise ValueError("Unknown fixture operation")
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
    if monitor_bus is not None:
        monitor_bus.close()
    bus.close()
