#!/usr/bin/python
"""JSONL host-Registry client of the official frontend, on one D-Bus connection.

Register a real desktop ID first. Commands: create/select/start (session token),
open-remote (holds the returned UnixFd), consume (remote token), stop-consumer,
close-remote, close-request, close-session, status, audit, quit. Every command
has a unique id; response events use the initiating request's id. Consumer
stdout facts are forwarded unchanged inside consumer events. No socket path,
PipeWire launcher, backend implementation, or synthetic media lives here.
"""
import argparse
import json
import os
import re
import signal
import stat
import subprocess
import sys
import threading
import time

import dbus
from dbus.mainloop.glib import DBusGMainLoop
from gi.repository import GLib


FRONTEND = "org.freedesktop.portal.Desktop"
ROOT = "/org/freedesktop/portal/desktop"
SCREENCAST = "org.freedesktop.portal.ScreenCast"
REQUEST = "org.freedesktop.portal.Request"
SESSION = "org.freedesktop.portal.Session"
BROKER = "org.freedesktop.DBus"


def wire(value):
    if isinstance(value, (bool, dbus.Boolean)):
        return bool(value)
    if isinstance(value, dict):
        return {str(key): wire(item) for key, item in value.items()}
    if isinstance(value, (list, tuple, dbus.Array, dbus.Struct)):
        return [wire(item) for item in value]
    if isinstance(value, str):
        return str(value)
    if isinstance(value, int):
        return int(value)
    if isinstance(value, float):
        return float(value)
    raise ValueError("Unrepresentable wire result: " + repr(value))


def token(value):
    if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_]+", value):
        raise ValueError("Token must be an object-path element")
    return value


def unsigned(value, bits=32):
    if isinstance(value, bool) or not isinstance(value, int) or not 0 <= value < 1 << bits:
        raise ValueError("Expected UInt" + str(bits))
    return value


class FrontendClient:
    def __init__(self, consumer):
        DBusGMainLoop(set_as_default=True)
        # No dbus.SessionBus(): the runner's explicit private address is required.
        self.bus = dbus.bus.BusConnection(os.environ["DBUS_SESSION_BUS_ADDRESS"])
        self.loop = GLib.MainLoop()
        self.consumer = os.path.abspath(consumer)
        self.owner = None
        self.registered = False
        self.requests = {}
        self.sessions = {}
        self.remotes = {}
        self.consumers = {}
        self.matches = []
        self.commands = set()
        self.errors = 0
        self.matches.append(self.bus.add_signal_receiver(
            self.name_changed, signal_name="NameOwnerChanged", dbus_interface=BROKER,
            bus_name=BROKER, path="/org/freedesktop/DBus"))

    def emit(self, value):
        value = dict(value)
        value.setdefault("observed_ns", time.monotonic_ns())
        print(json.dumps(value, ensure_ascii=True, separators=(",", ":")), flush=True)
        return GLib.SOURCE_REMOVE

    def failed(self, command, error):
        self.errors += 1
        return self.emit({"event": "error", "id": command.get("id"), "op": command.get("op"),
                          "error": error.get_dbus_name() if isinstance(error, dbus.DBusException) else type(error).__name__,
                          "message": str(error)})

    def name_changed(self, name, previous, owner):
        if str(name) in (FRONTEND, "org.freedesktop.impl.portal.desktop.kons"):
            self.emit({"event": "name-owner-changed", "name": str(name),
                       "previous": str(previous), "owner": str(owner)})

    def require_registered(self):
        if not self.registered:
            raise ValueError("Registry.Register with the real test desktop ID must precede all portal calls")

    def session(self, command):
        return self.sessions[token(command["session"])]

    def subscribe_session(self, session_token):
        if session_token in self.sessions:
            raise ValueError("Session token has already been used")
        sender = self.bus.get_unique_name()[1:].replace(".", "_")
        path = ROOT + "/session/" + sender + "/" + session_token
        entry = {"path": path, "created": False, "closed": 0, "streams": [], "close_requested": False}
        self.sessions[session_token] = entry

        def closed(details):
            try:
                entry["closed"] += 1
                if entry["closed"] != 1:
                    raise ValueError("Duplicate Session.Closed for " + path)
                self.emit({"event": "session-closed", "session": session_token, "path": path,
                           "details": wire(details)})
            except Exception as error:
                self.failed({"op": "session-signal", "id": session_token}, error)

        self.matches.append(self.bus.add_signal_receiver(
            closed, signal_name="Closed", dbus_interface=SESSION, bus_name=self.owner, path=path))
        return entry

    def options(self, command):
        result = {"handle_token": dbus.String(token(command["id"]))}
        operation = command["op"]
        supplied = command.get("options", {})
        allowed = {"types", "multiple", "cursor_mode", "persist_mode", "restore_token"} if operation == "select" else set()
        if set(supplied) - allowed:
            raise ValueError("Unexpected ScreenCast option: " + repr(set(supplied) - allowed))
        for key, value in supplied.items():
            if key in ("types", "cursor_mode", "persist_mode"):
                result[key] = dbus.UInt32(unsigned(value))
            elif key == "multiple":
                if not isinstance(value, bool):
                    raise ValueError("multiple must be a boolean")
                result[key] = dbus.Boolean(value)
            else:
                if not isinstance(value, str):
                    raise ValueError("restore_token must be a string")
                result[key] = dbus.String(value)
        if operation == "create":
            result["session_handle_token"] = dbus.String(token(command["session"]))
        return dbus.Dictionary(result, signature="sv")

    def request(self, command):
        self.require_registered()
        request_id = token(command["id"])
        if request_id in self.requests:
            raise ValueError("Request token has already been used")
        operation = command["op"]
        if operation == "create":
            entry = self.subscribe_session(token(command["session"]))
            method, signature = "CreateSession", "a{sv}"
            args = (self.options(command),)
        else:
            entry = self.session(command)
            if operation == "select":
                method, signature = "SelectSources", "oa{sv}"
                args = (dbus.ObjectPath(entry["path"]), self.options(command))
            else:
                method, signature = "Start", "osa{sv}"
                args = (dbus.ObjectPath(entry["path"]), command.get("parent", ""), self.options(command))
        sender = self.bus.get_unique_name()[1:].replace(".", "_")
        path = ROOT + "/request/" + sender + "/" + request_id
        request = {"path": path, "responses": 0, "closed": False, "method_error": None,
                   "method": method, "session": command["session"]}
        self.requests[request_id] = request

        def response(code, results):
            try:
                request["responses"] += 1
                if request["responses"] != 1:
                    raise ValueError("Duplicate Request.Response for " + path)
                if request["closed"]:
                    raise ValueError("Request.Response emitted after Request.Close completed")
                if int(code) == 0 and operation == "create":
                    if str(results.get("session_handle")) != entry["path"]:
                        raise ValueError("CreateSession returned a handle other than the pre-subscribed session path")
                    entry["created"] = True
                if int(code) == 0 and operation == "start":
                    streams = results.get("streams")
                    if not streams:
                        raise ValueError("Start succeeded without real streams")
                    serials = set()
                    for node_id, properties in streams:
                        unsigned(int(node_id))
                        serial = properties.get("pipewire-serial")
                        if not isinstance(serial, dbus.UInt64) or not unsigned(int(serial), 64):
                            raise ValueError("Stream pipewire-serial must be a nonzero wire UInt64")
                        if int(serial) in serials:
                            raise ValueError("Start returned duplicate PipeWire serials")
                        serials.add(int(serial))
                    entry["streams"] = wire(streams)
                self.emit({"event": "response", "id": request_id, "op": operation, "handle": path,
                           "session": command["session"], "response": int(code), "results": wire(results)})
            except Exception as error:
                self.failed(command, error)

        # These matches are installed synchronously before the corresponding call.
        self.matches.append(self.bus.add_signal_receiver(
            response, signal_name="Response", dbus_interface=REQUEST, bus_name=self.owner, path=path))

        def sent(handle):
            if str(handle) != path:
                self.failed(command, ValueError("Returned request path differs from pre-subscribed path: " + str(handle)))
            else:
                self.emit({"event": "sent", "id": request_id, "op": operation, "session": command["session"], "handle": path})

        def rejected(error):
            request["method_error"] = str(error)
            self.failed(command, error)

        self.bus.call_async(self.owner, ROOT, SCREENCAST, method, signature, args,
                            reply_handler=sent, error_handler=rejected, timeout=30)

    def register(self, command):
        if self.registered:
            raise ValueError("This connection has already registered its application identity")
        self.owner = str(self.bus.get_name_owner(FRONTEND))
        app_id = command["app_id"]
        self.bus.call_blocking(self.owner, ROOT, "org.freedesktop.host.portal.Registry", "Register", "sa{sv}",
                               (app_id, dbus.Dictionary({}, signature="sv")), timeout=30)
        self.registered = True
        properties = {}
        for key in ("version", "AvailableSourceTypes", "AvailableCursorModes"):
            properties[key] = wire(self.bus.call_blocking(
                self.owner, ROOT, "org.freedesktop.DBus.Properties", "Get", "ss", (SCREENCAST, key), timeout=30))
        self.emit({"event": "registered", "id": command["id"], "app_id": app_id,
                   "owner": self.bus.get_unique_name(), "frontend_owner": self.owner,
                   "properties": properties, "registry_is_sandbox_proof": False})

    def open_remote(self, command):
        self.require_registered()
        remote_id = token(command["id"])
        if remote_id in self.remotes:
            raise ValueError("Remote id has already been used")
        entry = self.session(command)
        self.remotes[remote_id] = {"fd": None, "session": command["session"], "state": "opening"}

        def opened(unix_fd):
            fd = None
            try:
                if not isinstance(unix_fd, dbus.types.UnixFd):
                    raise ValueError("OpenPipeWireRemote did not return a D-Bus UnixFd")
                fd = unix_fd.take()
                info = os.fstat(fd)
                if not stat.S_ISSOCK(info.st_mode):
                    raise ValueError("Frontend UnixFd is not a socket")
                os.set_inheritable(fd, False)
                self.remotes[remote_id].update(fd=fd, state="held", device=info.st_dev, inode=info.st_ino)
                fd = None
                self.emit({"event": "remote-opened", "id": remote_id, "session": command["session"],
                           "fd": self.remotes[remote_id]["fd"], "device": info.st_dev, "inode": info.st_ino,
                           "origin": "frontend-OpenPipeWireRemote", "consumer_connected": False})
            except Exception as error:
                if fd is not None:
                    os.close(fd)
                self.remotes[remote_id]["state"] = "failed"
                self.failed(command, error)

        def rejected(error):
            self.remotes[remote_id]["state"] = "failed"
            self.failed(command, error)

        self.bus.call_async(self.owner, ROOT, SCREENCAST, "OpenPipeWireRemote", "oa{sv}",
                            (dbus.ObjectPath(entry["path"]), dbus.Dictionary({}, signature="sv")),
                            reply_handler=opened, error_handler=rejected, timeout=30)

    def consumer_fact(self, consumer_id, fact):
        entry = self.consumers[consumer_id]
        event = fact["event"]
        entry["counts"][event] = entry["counts"].get(event, 0) + 1
        entry["last"][event] = fact
        self.emit({"event": "consumer", "consumer": consumer_id, "pid": entry["process"].pid, "fact": fact})
        return GLib.SOURCE_REMOVE

    def consumer_done(self, consumer_id, returncode):
        entry = self.consumers[consumer_id]
        entry["returncode"] = returncode
        self.emit({"event": "consumer-exit", "consumer": consumer_id, "pid": entry["process"].pid,
                   "returncode": returncode, "serial": entry["serial"], "remote": entry["remote"],
                   "counts": entry["counts"], "summary": entry["last"].get("summary"),
                   "stderr": entry["stderr"]})
        return GLib.SOURCE_REMOVE

    def read_consumer(self, consumer_id):
        entry = self.consumers[consumer_id]
        process = entry["process"]

        def stderr():
            for line in process.stderr:
                # Retain bounded diagnostics, never mix arbitrary text with JSONL.
                entry["stderr"] = (entry["stderr"] + line)[-65536:]
            process.stderr.close()

        diagnostics = threading.Thread(target=stderr, daemon=True)
        diagnostics.start()
        try:
            for line in process.stdout:
                fact = json.loads(line)
                if not isinstance(fact, dict) or not isinstance(fact.get("event"), str):
                    raise ValueError("Independent consumer emitted an invalid JSONL fact")
                GLib.idle_add(self.consumer_fact, consumer_id, fact)
        except Exception as error:
            GLib.idle_add(self.failed, {"op": "consume", "id": consumer_id}, error)
            if process.poll() is None:
                process.terminate()
        finally:
            process.stdout.close()
            returncode = process.wait()
            diagnostics.join()
            GLib.idle_add(self.consumer_done, consumer_id, returncode)

    def consume(self, command):
        consumer_id = token(command["id"])
        if consumer_id in self.consumers:
            raise ValueError("Consumer id has already been used")
        remote_id = token(command["remote"])
        remote = self.remotes[remote_id]
        if remote["state"] != "held" or remote["fd"] is None:
            raise ValueError("A remote FD may be inherited by exactly one consumer")
        session = self.sessions[remote["session"]]
        if "serial" in command:
            serial = unsigned(command["serial"], 64)
        else:
            stream = session["streams"][unsigned(command.get("stream", 0))]
            serial = unsigned(stream[1]["pipewire-serial"], 64)
        frames = unsigned(command.get("frames", 6), 64)
        slow_ms = unsigned(command.get("slow_ms", 0))
        timeout_ms = unsigned(command.get("timeout_ms", 30000))
        if not serial or not frames or not 0 < timeout_ms <= 3600000 or slow_ms > 60000:
            raise ValueError("Invalid serial, frame count, slow_ms or timeout_ms")
        output = os.path.abspath(command["output"])
        fd = remote["fd"]
        arguments = [self.consumer, "--fd=" + str(fd), "--serial=" + str(serial), "--frames=" + str(frames),
                     "--output=" + output, "--slow-ms=" + str(slow_ms), "--timeout-ms=" + str(timeout_ms)]
        # Inherit the mask across exec as well: an owned stop may arrive before
        # the consumer reaches main and installs its PipeWire signal sources.
        previous_mask = signal.pthread_sigmask(signal.SIG_BLOCK, {signal.SIGINT, signal.SIGTERM})
        try:
            process = subprocess.Popen(arguments, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                       text=True, encoding="utf-8", errors="strict", close_fds=True, pass_fds=(fd,))
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK, previous_mask)
        # Close the parent's copy immediately; it must not extend the remote's life.
        os.close(fd)
        remote.update(fd=None, state="consumed", consumer=consumer_id)
        self.consumers[consumer_id] = {"process": process, "remote": remote_id, "serial": serial,
                                       "counts": {}, "last": {}, "returncode": None, "stderr": ""}
        self.emit({"event": "consumer-started", "id": consumer_id, "consumer": consumer_id, "pid": process.pid,
                   "remote": remote_id, "session": remote["session"], "serial": serial, "output": output,
                   "arguments": arguments, "inherited_device": remote["device"], "inherited_inode": remote["inode"],
                   "ordinary_socket_fallback": False})
        threading.Thread(target=self.read_consumer, args=(consumer_id,), daemon=True).start()

    def close_object(self, command, interface, path, event, completed=None):
        def closed():
            if completed:
                completed()
            self.emit({"event": event, "id": command["id"], "path": path, "session": command.get("session")})

        self.bus.call_async(self.owner, path, interface, "Close", "", (), reply_handler=closed,
                            error_handler=lambda error: self.failed(command, error), timeout=30)

    def snapshot(self):
        return {"requests": self.requests, "sessions": self.sessions, "remotes": self.remotes,
                "consumers": {name: {"pid": value["process"].pid, "returncode": value["process"].poll(),
                                      "serial": value["serial"], "remote": value["remote"],
                                      "counts": value["counts"], "last": value["last"]}
                              for name, value in self.consumers.items()}}

    def handle(self, command):
        try:
            operation = command["op"]
            command_id = token(command["id"])
            if command_id in self.commands:
                raise ValueError("Command id has already been used")
            self.commands.add(command_id)
            if operation == "register":
                self.register(command)
            elif operation in ("create", "select", "start"):
                self.request(command)
            elif operation == "open-remote":
                self.open_remote(command)
            elif operation == "consume":
                self.consume(command)
            elif operation == "close-remote":
                remote = self.remotes[token(command["remote"])]
                if remote["state"] != "held":
                    raise ValueError("Remote is not held by the frontend client")
                os.close(remote["fd"])
                remote.update(fd=None, state="closed")
                self.emit({"event": "remote-closed", "id": command_id, "remote": command["remote"]})
            elif operation == "stop-consumer":
                entry = self.consumers[token(command["consumer"])]
                if entry["process"].poll() is not None:
                    raise ValueError("Consumer is already stopped")
                entry["process"].send_signal(signal.SIGTERM)
                self.emit({"event": "consumer-stop-sent", "id": command_id, "consumer": command["consumer"],
                           "pid": entry["process"].pid, "signal": signal.SIGTERM})
            elif operation == "close-request":
                request = self.requests[token(command["request"])]
                self.close_object(command, REQUEST, request["path"], "request-close-returned",
                                  lambda: request.update(closed=True, closed_responses=request["responses"]))
            elif operation == "close-session":
                entry = self.session(command)
                self.close_object(command, SESSION, entry["path"], "session-close-returned",
                                  lambda: entry.update(close_requested=True))
            elif operation in ("status", "audit"):
                snapshot = self.snapshot()
                if operation == "audit":
                    for request in self.requests.values():
                        expected = request["closed_responses"] if request["closed"] else (0 if request["method_error"] else 1)
                        if request["responses"] != expected:
                            raise ValueError("Unexpected frontend response count: " + repr(request))
                    names = [str(name) for name in self.bus.list_names()]
                    foreign = [name for name in names if name.startswith("org.freedesktop.impl.portal.desktop.")
                               and name != "org.freedesktop.impl.portal.desktop.kons"]
                    if foreign:
                        raise ValueError("Foreign backend appeared on the isolated bus: " + repr(foreign))
                    snapshot["names"] = names
                self.emit({"event": operation, "id": command_id, **snapshot,
                           "errors": self.errors, "registry_is_sandbox_proof": False})
            elif operation == "quit":
                self.loop.quit()
            else:
                raise ValueError("Unknown fixture operation: " + str(operation))
        except Exception as error:
            self.failed(command, error)
        return GLib.SOURCE_REMOVE

    def read_commands(self):
        try:
            for line in sys.stdin:
                try:
                    command = json.loads(line)
                    if not isinstance(command, dict):
                        raise ValueError("Command must be a JSON object")
                    GLib.idle_add(self.handle, command)
                except Exception as error:
                    GLib.idle_add(self.failed, {"op": "stdin"}, error)
        finally:
            GLib.idle_add(self.loop.quit)

    def run(self):
        threading.Thread(target=self.read_commands, daemon=True).start()
        self.emit({"event": "ready", "owner": self.bus.get_unique_name(), "pid": os.getpid(),
                   "consumer_executable": self.consumer, "registry_is_sandbox_proof": False})
        try:
            self.loop.run()
        finally:
            for remote in self.remotes.values():
                if remote["fd"] is not None:
                    os.close(remote["fd"])
                    remote.update(fd=None, state="closed")
            for entry in self.consumers.values():
                process = entry["process"]
                if process.poll() is None:
                    process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
            for match in self.matches:
                match.remove()
            self.bus.close()
            self.emit({"event": "cleanup", "held_fds": 0,
                       "consumers": {name: value["process"].returncode for name, value in self.consumers.items()}})


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--consumer", required=True, help="Already-built independent pipewire-consumer executable")
    args = parser.parse_args()
    FrontendClient(args.consumer).run()


if __name__ == "__main__":
    main()
