#!/usr/bin/python
"""Real GTK3 FileChooserNative, sharing GTK's singleton GIO bus connection.

The JSON channel only arms a request. A real Wayland keyboard event must activate
its focused GTK button, and selection/cancellation happens in Kons's native UI.
Host Registry registration is intentionally not sandbox authorization evidence.
"""
import argparse
import base64
import json
import os
import sys
import threading

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib

APP_ID = "uk.yurin.kons.PortalToolkitGtk"
FRONTEND = "org.freedesktop.portal.Desktop"
ROOT = "/org/freedesktop/portal/desktop"


def emit(event, **values):
    print(json.dumps({"event": event, **values}, ensure_ascii=True), flush=True)


parser = argparse.ArgumentParser()
parser.add_argument("--directory", required=True)
args = parser.parse_args()
if os.environ.get("GTK_USE_PORTAL") != "1" or os.environ.get("GDK_BACKEND") != "wayland":
    raise RuntimeError("GTK_USE_PORTAL=1 and GDK_BACKEND=wayland are required")
if not os.path.isdir(args.directory):
    raise RuntimeError("The owned chooser input directory is absent")

# GTK and GApplication use g_bus_get's singleton too. Register before importing
# GTK/initializing settings, not on a separate dbus-python BusConnection.
connection = Gio.bus_get_sync(Gio.BusType.SESSION, None)
connection.call_sync(FRONTEND, ROOT, "org.freedesktop.host.portal.Registry", "Register",
                     GLib.Variant("(sa{sv})", (APP_ID, {})), GLib.VariantType.new("()"),
                     Gio.DBusCallFlags.NO_AUTO_START, 30000, None)
unique = connection.get_unique_name()
frontend_owner = connection.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus",
                                      "org.freedesktop.DBus", "GetNameOwner",
                                      GLib.Variant("(s)", (FRONTEND,)), GLib.VariantType.new("(s)"),
                                      Gio.DBusCallFlags.NO_AUTO_START, 30000, None).unpack()[0]
emit("registered", app_id=APP_ID, unique=unique, registry_is_sandbox_proof=False)

GLib.set_prgname(APP_ID)
GLib.set_application_name("Kons GTK native chooser")
gi.require_version("Gtk", "3.0")
gi.require_version("Gdk", "3.0")
from gi.repository import Gdk, Gtk

app = Gtk.Application(application_id=APP_ID, flags=Gio.ApplicationFlags.FLAGS_NONE)
app.register(None)
if app.get_dbus_connection().get_unique_name() != unique:
    raise RuntimeError("GTK application and Registry must use the same session bus connection")
if Gio.bus_get_sync(Gio.BusType.SESSION, None).get_unique_name() != unique:
    raise RuntimeError("GTK's shared GIO connection changed after registration")

window = None
button = None
dialog = None
armed = None
last_request = None
last_input = None
requests = set()
responses = set()
portal_responses = set()


def portal_response(bus, sender, path, interface, member, parameters, data):
    try:
        prefix = ROOT + "/request/" + unique[1:].replace(".", "_") + "/"
        if not path.startswith(prefix):
            return
        if sender != frontend_owner or parameters.get_type_string() != "(ua{sv})":
            raise RuntimeError("Unexpected frontend Response sender/signature")
        if last_request is None or last_request in portal_responses:
            raise RuntimeError("Unowned or duplicate native chooser Response")
        portal_responses.add(last_request)
        code, results = parameters.unpack()
        emit("portal-response", id=last_request, handle=path, response=code,
             uris=results.get("uris", []), sender=sender, signature=parameters.get_type_string())
    except Exception as error:
        emit("error", message=str(error), error=type(error).__name__)
        app.quit()


signal_id = connection.signal_subscribe(frontend_owner, "org.freedesktop.portal.Request", "Response",
                                       None, None, Gio.DBusSignalFlags.NONE, portal_response, None)
connection.flush_sync(None)


def response(native, response_id, request_id):
    global dialog
    try:
        if request_id in responses or native is not dialog:
            raise RuntimeError("Duplicate or stale GTK response")
        responses.add(request_id)
        accepted = response_id == Gtk.ResponseType.ACCEPT
        chosen = native.get_file()
        uri = chosen.get_uri() if chosen else None
        result = {"id": request_id, "response": int(response_id), "accepted": accepted,
                  "uri": uri, "unique": connection.get_unique_name(), "content_base64": None,
                  "filename": chosen.get_path() if chosen else None}
        if accepted:
            if chosen is None:
                raise RuntimeError("GTK accepted without a GFile")
            ok, contents, etag = chosen.load_contents(None)
            if not ok:
                raise RuntimeError("The actual GTK callback cannot read its selected GFile")
            result["content_base64"] = base64.b64encode(contents).decode("ascii")
            info = os.stat(chosen.get_path())
            result.update(device=info.st_dev, inode=info.st_ino, path_bytes=list(os.fsencode(chosen.get_path())))
        emit("gtk-response", **result)
    except Exception as error:
        emit("error", id=request_id, error=type(error).__name__, message=str(error))
        app.quit()
    finally:
        native.destroy()
        dialog = None
        if button is not None:
            button.set_sensitive(True)
            button.grab_focus()


def native_input(widget, event):
    global last_input
    if armed is not None:
        last_input = (armed, int(event.type), event.get_time())
    return False


def clicked(widget):
    global armed, last_request, dialog
    try:
        if armed is None or dialog is not None:
            raise RuntimeError("Native GTK button was not armed")
        # GtkButton may delay its clicked signal for the key activation animation.
        # Retain the real event value instead of consulting a later current event.
        if last_input is None or last_input[0] != armed:
            raise RuntimeError("The GTK request must originate in real Wayland input")
        request_id = armed
        armed = None
        last_request = request_id
        widget.set_sensitive(False)
        native = Gtk.FileChooserNative.new("Kons GTK toolkit " + request_id, window,
                                           Gtk.FileChooserAction.OPEN, "Open", "Cancel")
        dialog = native
        native.set_modal(True)
        native.set_select_multiple(False)
        if not native.set_current_folder(args.directory):
            raise RuntimeError("GTK could not set the real chooser input directory")
        text_filter = Gtk.FileFilter()
        text_filter.set_name("Text documents")
        text_filter.add_pattern("*.txt")
        native.add_filter(text_filter)
        native.connect("response", response, request_id)
        emit("gtk-request", id=request_id, event_type=last_input[1], event_time=last_input[2],
             unique=connection.get_unique_name(), chooser_type=type(native).__name__)
        native.show()
    except Exception as error:
        emit("error", error=type(error).__name__, message=str(error))
        app.quit()


def activate(application):
    global window, button
    window = Gtk.ApplicationWindow(application=application)
    window.set_title("Kons GTK native FileChooserNative verification")
    window.set_default_size(440, 180)
    button = Gtk.Button.new_with_label("Open real portal file chooser")
    button.set_margin_top(28)
    button.set_margin_bottom(28)
    button.set_margin_start(24)
    button.set_margin_end(24)
    for signal in ("key-press-event", "key-release-event", "button-press-event", "button-release-event"):
        button.connect(signal, native_input)
    button.connect("clicked", clicked)
    window.add(button)

    def mapped(widget, event):
        display = widget.get_display()
        if "Wayland" not in type(display).__name__:
            emit("error", message="GTK did not create a real Wayland window", display=type(display).__name__)
            application.quit()
            return False
        button.grab_focus()
        emit("ready", app_id=APP_ID, unique=unique, display=type(display).__name__)
        return False

    window.connect("map-event", mapped)
    window.connect("delete-event", lambda *_: application.quit())
    window.show_all()
    button.grab_focus()


def command(value):
    global armed, last_input
    try:
        operation = value["op"]
        if operation == "arm":
            request_id = value["id"]
            if window is None or armed is not None or dialog is not None or request_id in requests:
                raise RuntimeError("A native GTK request is already pending or reused")
            requests.add(request_id)
            armed = request_id
            last_input = None
            button.set_sensitive(True)
            button.grab_focus()
            emit("armed", id=request_id, focused=window.get_focus() is button)
        elif operation == "quit":
            app.quit()
        else:
            raise ValueError("Unknown toolkit GTK operation: " + operation)
    except Exception as error:
        emit("error", error=type(error).__name__, message=str(error))
        app.quit()
    return GLib.SOURCE_REMOVE


def read_commands():
    try:
        for line in sys.stdin:
            GLib.idle_add(command, json.loads(line))
    except Exception as error:
        GLib.idle_add(lambda message=str(error): (emit("error", message=message), app.quit(), GLib.SOURCE_REMOVE)[-1])
    finally:
        GLib.idle_add(app.quit)


app.connect("activate", activate)
threading.Thread(target=read_commands, name="toolkit-gtk-input", daemon=True).start()
try:
    result = app.run([sys.argv[0]])
finally:
    if dialog is not None:
        dialog.destroy()
        dialog = None
    if window is not None:
        window.destroy()
    connection.signal_unsubscribe(signal_id)
    emit("cleanup", active_dialog=False, request_count=len(requests), response_count=len(responses),
         portal_response_count=len(portal_responses), registry_is_sandbox_proof=False)
sys.exit(result)
