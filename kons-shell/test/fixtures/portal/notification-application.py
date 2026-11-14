#!/usr/bin/python
"""A small real D-Bus-activatable org.freedesktop.Application with a Wayland window.

The private smoke service launches this executable only through normal D-Bus
activation. Activate/ActivateAction/Open record their actual typed arguments;
activation tokens are consumed by the real xdg-activation Wayland client.
"""
import argparse
import json
import os
import signal
import subprocess
import sys

from gi.repository import Gio, GLib

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--app-id", required=True)
parser.add_argument("--log", required=True)
parser.add_argument("--native-client", required=True)
parser.add_argument("--window-log", required=True)
args = parser.parse_args()
loop = GLib.MainLoop()
path = "/" + args.app_id.replace(".", "/").replace("-", "_")
log = open(args.log, "a", encoding="utf-8", buffering=1)
window_output = open(args.window_log, "a", encoding="utf-8", buffering=1)
window = None
owned_name = False
registration = None


def normalize(value):
    if isinstance(value, GLib.Variant):
        return normalize(value.unpack())
    if isinstance(value, dict):
        return {str(key): normalize(item) for key, item in value.items()}
    if isinstance(value, (tuple, list)):
        return [normalize(item) for item in value]
    return value


def record(event, **values):
    value = {"event": event, "pid": os.getpid(), "app_id": args.app_id, **values}
    log.write(json.dumps(value, ensure_ascii=True) + "\n")
    log.flush()
    os.fsync(log.fileno())

record("process-started", executable=os.path.realpath(__file__))
connection = Gio.DBusConnection.new_for_address_sync(
    os.environ["DBUS_SESSION_BUS_ADDRESS"],
    Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION,
    None, None)

def typed(value):
    return {"signature": value.get_type_string(), "value": normalize(value.unpack())}


def show_window(platform):
    global window
    token = platform.get("activation-token")
    if window is None or window.poll() is not None:
        environment = os.environ.copy()
        environment.pop("DISPLAY", None)
        environment.pop("DESKTOP_STARTUP_ID", None)
        environment.pop("XDG_ACTIVATION_TOKEN", None)
        if token:
            environment["XDG_ACTIVATION_TOKEN"] = token
        window = subprocess.Popen([args.native_client, args.app_id], env=environment,
                                  stdin=subprocess.PIPE, stdout=window_output, stderr=window_output,
                                  text=True, bufsize=1)
        record("window-started", window_pid=window.pid, activation_token=token)
    elif token:
        window.stdin.write("activate " + token + "\n")
        window.stdin.flush()
        record("window-activation-sent", window_pid=window.pid, activation_token=token)


xml = """<node><interface name="org.freedesktop.Application">
<method name="Activate"><arg type="a{sv}" direction="in" name="platform_data"/></method>
<method name="Open"><arg type="as" direction="in" name="uris"/><arg type="a{sv}" direction="in" name="platform_data"/></method>
<method name="ActivateAction"><arg type="s" direction="in" name="action_name"/><arg type="av" direction="in" name="parameter"/><arg type="a{sv}" direction="in" name="platform_data"/></method>
</interface></node>"""
interface = Gio.DBusNodeInfo.new_for_xml(xml).interfaces[0]


def method_call(bus, sender, object_path, interface_name, method, parameters, invocation):
    try:
        if method == "ActivateAction":
            values = parameters.get_child_value(1)
            platform = parameters.get_child_value(2)
            record("activate-action", sender=sender, path=object_path, interface=interface_name,
                   method=method, signature=parameters.get_type_string(),
                   action=parameters.get_child_value(0).unpack(),
                   parameters=[typed(values.get_child_value(index).get_variant()) for index in range(values.n_children())],
                   platform=typed(platform))
        elif method in ("Activate", "Open"):
            platform = parameters.get_child_value(0 if method == "Activate" else 1)
            record("activate" if method == "Activate" else "open", sender=sender, path=object_path,
                   interface=interface_name, method=method, signature=parameters.get_type_string(),
                   platform=typed(platform),
                   **({"uris": parameters.get_child_value(0).unpack()} if method == "Open" else {}))
        else:
            invocation.return_dbus_error("org.freedesktop.DBus.Error.UnknownMethod", method)
            return
        show_window(platform.unpack())
        invocation.return_value(GLib.Variant("()", ()))
    except Exception as error:
        record("error", method=method, message=str(error))
        invocation.return_dbus_error("org.freedesktop.DBus.Error.Failed", str(error))


def stopping():
    loop.quit()
    return GLib.SOURCE_REMOVE


GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGTERM, stopping)
GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGINT, stopping)
try:
    registration = connection.register_object(path, interface, method_call, None, None)
    result = connection.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                                  "RequestName", GLib.Variant("(su)", (args.app_id, 4)), None,
                                  Gio.DBusCallFlags.NO_AUTO_START, 30000, None).unpack()[0]
    if result != 1:
        raise RuntimeError("The private application name is already owned")
    owned_name = True
    record("application-started", owner=connection.get_unique_name(), path=path,
           dbus_starter_bus_type=os.environ.get("DBUS_STARTER_BUS_TYPE"),
           wayland_display=os.environ.get("WAYLAND_DISPLAY"), display=os.environ.get("DISPLAY"))
    loop.run()
except Exception as error:
    record("error", message=str(error))
    raise
finally:
    if window is not None:
        try:
            if window.poll() is None:
                window.stdin.write("quit\n")
                window.stdin.flush()
        except (BrokenPipeError, OSError):
            pass
        try:
            window.wait(timeout=5)
        except subprocess.TimeoutExpired:
            window.terminate()
            try:
                window.wait(timeout=5)
            except subprocess.TimeoutExpired:
                window.kill()
                window.wait(timeout=5)
        try:
            window.stdin.close()
        except BrokenPipeError:
            # The compositor may already have closed the child's Wayland connection.
            pass
    if registration is not None:
        connection.unregister_object(registration)
    if owned_name and not connection.is_closed():
        connection.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus",
                             "ReleaseName", GLib.Variant("(s)", (args.app_id,)), None,
                             Gio.DBusCallFlags.NO_AUTO_START, 30000, None)
    connection.close_sync(None)
    record("application-stopped")
    window_output.close()
    log.close()
