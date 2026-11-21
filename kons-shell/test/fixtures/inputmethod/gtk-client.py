#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Real Wayland GTK3 Entry/TextView; JSONL observation, never text injection.

Invoke with GDK_BACKEND=wayland GTK_IM_MODULE=wayland and WAYLAND_DISPLAY set
only for this client. --log PATH optionally duplicates stdout JSONL to a file.
The initial target is entry; TextView starts empty. All value/selection changes
must come from actual Wayland keyboard/touch/IM input, not this control channel.

stdin accepts one JSON object per line (id is echoed):
  {"op":"snapshot","id":"barrier-1"} -> event=snapshot, state=actual widgets
  {"op":"focus","target":"textview","id":"focus-2"} -> event=focused
  {"op":"quit","id":"done"} -> event=final and a normal exit
snapshot/focus responses run at GLib idle priority after preceding GTK events.
EOF, window close, SIGINT and SIGTERM also emit final. No operation inserts,
clears or selects text. GTK offsets are Unicode scalar offsets; snapshots also
supply exact UTF-16 and UTF-8 offsets for comparison with browser/native clients.
Entry/TextView's preedit-changed signals expose text, not an IM cursor position;
this fixture does not invent unavailable preedit cursor information.
"""

import argparse
import json
import os
from pathlib import Path
import signal
import sys
import threading
import time

APP_ID = "uk.yurin.kons.InputMethodGtk"
TITLE = "Kons GTK input-method acceptance"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path, help="duplicate the JSON event stream to an owned artifact file")
    args = parser.parse_args()
    log = args.log.open("x", encoding="utf-8") if args.log else None
    sequence = 0
    window = entry = textview = buffer = None
    preedit = {"entry": "", "textview": ""}
    quitting = False
    exit_code = 0

    def offsets(text, cursor, anchor):
        result = {"text": text, "cursorCodePoints": cursor, "anchorCodePoints": anchor,
                  "selectionStartCodePoints": min(cursor, anchor), "selectionEndCodePoints": max(cursor, anchor)}
        for name, position in (("cursor", cursor), ("anchor", anchor)):
            prefix = text[:position]
            result[name + "Utf16"] = len(prefix.encode("utf-16-le")) // 2
            result[name + "Bytes"] = len(prefix.encode("utf-8"))
        return result

    def snapshot():
        if window is None or entry is None or buffer is None:
            return None
        entry_state = offsets(entry.get_text(), entry.get_position(), entry.get_property("selection-bound"))
        begin, end = buffer.get_bounds()
        text_state = offsets(buffer.get_text(begin, end, True),
                             buffer.get_iter_at_mark(buffer.get_insert()).get_offset(),
                             buffer.get_iter_at_mark(buffer.get_selection_bound()).get_offset())
        entry_state.update(focused=entry.has_focus(), preedit=preedit["entry"])
        text_state.update(focused=textview.has_focus(), preedit=preedit["textview"])
        return {"focusedTarget": "entry" if entry.has_focus() else "textview" if textview.has_focus() else None,
                "windowActive": window.is_active(), "targets": {"entry": entry_state, "textview": text_state}}

    def emit(event, **values):
        nonlocal sequence
        sequence += 1
        record = {"event": event, "sequence": sequence, "monotonicTimeNs": time.monotonic_ns(),
                  "state": snapshot(), **values}
        line = json.dumps(record, ensure_ascii=True)
        print(line, flush=True)
        if log:
            log.write(line + "\n")
            log.flush()

    def fail(error):
        nonlocal exit_code
        exit_code = 1
        emit("error", error=type(error).__name__, message=str(error))
        finish("error")

    try:
        if os.environ.get("GDK_BACKEND") != "wayland" or os.environ.get("GTK_IM_MODULE") != "wayland":
            raise RuntimeError("GDK_BACKEND=wayland GTK_IM_MODULE=wayland are required; host IM routing is not accepted")
        if not os.environ.get("WAYLAND_DISPLAY") or not os.environ.get("XDG_RUNTIME_DIR"):
            raise RuntimeError("Set the Kons client WAYLAND_DISPLAY and its XDG_RUNTIME_DIR")
        import gi
        gi.require_version("Gtk", "3.0")
        gi.require_version("Gdk", "3.0")
        from gi.repository import Gdk, GLib, Gtk

        GLib.set_prgname(APP_ID)
        GLib.set_application_name(TITLE)
        Gdk.set_allowed_backends("wayland")
        initialized, _ = Gtk.init_check([sys.argv[0]])
        if not initialized:
            raise RuntimeError("GTK could not connect to the selected Kons Wayland display")

        def finish(reason, request_id=None):
            nonlocal quitting
            if not quitting:
                quitting = True
                emit("final", reason=reason, id=request_id)
                if Gtk.main_level() > 0:
                    Gtk.main_quit()
            return GLib.SOURCE_REMOVE

        def changed(target, event, **values):
            if not quitting:
                emit(event, target=target, **values)

        def composing(widget, text, target):
            preedit[target] = text
            changed(target, "preedit-changed", text=text)

        def native_key(widget, event, target):
            changed(target, "key-press" if event.type == Gdk.EventType.KEY_PRESS else "key-release",
                    keyval=int(event.keyval), hardwareKeycode=int(event.hardware_keycode),
                    unicode=int(Gdk.keyval_to_unicode(event.keyval)), states=int(event.state),
                    timeMillis=int(event.time), sendEvent=bool(event.send_event))
            return False

        window = Gtk.Window(type=Gtk.WindowType.TOPLEVEL)
        window.set_title(TITLE)
        window.set_default_size(640, 440)
        window.set_wmclass(APP_ID, APP_ID)
        column = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12)
        column.set_border_width(18)
        heading = Gtk.Label(label="Real GTK Wayland input: Entry and TextView")
        heading.set_xalign(0)
        column.pack_start(heading, False, False, 0)
        label = Gtk.Label(label="Entry (single line)")
        label.set_xalign(0)
        column.pack_start(label, False, False, 0)
        entry = Gtk.Entry()
        entry.set_name("ime-entry")
        entry.set_input_purpose(Gtk.InputPurpose.FREE_FORM)
        column.pack_start(entry, False, False, 0)
        label = Gtk.Label(label="TextView (multiline)")
        label.set_xalign(0)
        column.pack_start(label, False, False, 0)
        textview = Gtk.TextView()
        textview.set_name("ime-textview")
        textview.set_wrap_mode(Gtk.WrapMode.WORD_CHAR)
        textview.set_input_purpose(Gtk.InputPurpose.FREE_FORM)
        buffer = textview.get_buffer()
        scroll = Gtk.ScrolledWindow()
        scroll.set_policy(Gtk.PolicyType.AUTOMATIC, Gtk.PolicyType.AUTOMATIC)
        scroll.add(textview)
        column.pack_start(scroll, True, True, 0)
        instructions = Gtk.Label(label="Use real keys or the Kons OSK. Tab switches targets; no fixture API edits text.")
        instructions.set_xalign(0)
        instructions.set_line_wrap(True)
        column.pack_start(instructions, False, False, 0)
        window.add(column)

        # Observe only: returning False leaves GTK's actual key/IM machinery in
        # charge. Insert/delete notifications describe toolkit changes and are
        # not connected to any text-mutating fixture callback.
        for target, widget in (("entry", entry), ("textview", textview)):
            widget.connect("preedit-changed", composing, target)
            widget.connect("key-press-event", native_key, target)
            widget.connect("key-release-event", native_key, target)
            widget.connect("focus-in-event", lambda widget, event, target=target: (changed(target, "focus-in"), False)[1])
            widget.connect("focus-out-event", lambda widget, event, target=target: (changed(target, "focus-out"), False)[1])
            widget.connect("button-press-event", lambda widget, event, target=target: (
                changed(target, "button-press", button=int(event.button), x=float(event.x), y=float(event.y),
                        timeMillis=int(event.time), sendEvent=bool(event.send_event)), False)[1])
        entry.connect("changed", lambda *_: changed("entry", "changed"))
        entry.connect("notify::cursor-position", lambda *_: changed("entry", "selection-changed"))
        entry.connect("notify::selection-bound", lambda *_: changed("entry", "selection-changed"))
        entry.connect("activate", lambda *_: changed("entry", "activate"))
        buffer.connect("changed", lambda *_: changed("textview", "changed"))
        buffer.connect("mark-set", lambda source, location, mark: changed(
            "textview", "selection-changed", mark=mark.get_name(), offsetCodePoints=location.get_offset())
            if mark in (source.get_insert(), source.get_selection_bound()) else None)
        entry.connect("insert-text", lambda widget, text, length, position: changed(
            "entry", "insert-text", text=text, lengthBytes=int(length)))
        entry.connect("delete-text", lambda widget, begin, end: changed(
            "entry", "delete-text", beginCodePoints=int(begin), endCodePoints=int(end)))
        buffer.connect("insert-text", lambda source, location, text, length: changed(
            "textview", "insert-text", text=text, lengthBytes=int(length), positionCodePoints=location.get_offset()))
        buffer.connect("delete-range", lambda source, begin, end: changed(
            "textview", "delete-text", beginCodePoints=begin.get_offset(), endCodePoints=end.get_offset()))

        def allocation(widget, rectangle, target):
            origin = widget.translate_coordinates(window, 0, 0)
            changed(target, "geometry", rect={"x": origin[0], "y": origin[1],
                    "width": rectangle.width, "height": rectangle.height} if origin else None)

        entry.connect("size-allocate", allocation, "entry")
        textview.connect("size-allocate", allocation, "textview")

        def command(value):
            try:
                if quitting:
                    return GLib.SOURCE_REMOVE
                if not isinstance(value, dict):
                    raise ValueError("Each control line must be a JSON object")
                operation = value.get("op")
                request_id = value.get("id")
                if operation == "snapshot":
                    emit("snapshot", id=request_id)
                elif operation == "focus":
                    target = value.get("target")
                    widgets = {"entry": entry, "textview": textview}
                    if target not in widgets:
                        raise ValueError("focus target must be entry or textview")
                    widgets[target].grab_focus()
                    emit("focused", id=request_id, target=target)
                elif operation == "quit":
                    finish("command", request_id)
                else:
                    raise ValueError("Only snapshot, focus and quit are supported; text injection is forbidden")
            except Exception as error:
                fail(error)
            return GLib.SOURCE_REMOVE

        def read_commands():
            try:
                for line in sys.stdin:
                    try:
                        value = json.loads(line)
                    except ValueError as error:
                        GLib.idle_add(fail, error)
                        return
                    GLib.idle_add(command, value)
            except Exception as error:
                GLib.idle_add(fail, error)
            finally:
                GLib.idle_add(finish, "stdin-eof")

        def mapped(widget, event):
            display = widget.get_display()
            if not isinstance(display, Gdk.Display) or "Wayland" not in type(display).__name__:
                fail(RuntimeError(f"GTK did not create a Wayland window: {type(display).__name__}"))
            else:
                entry.grab_focus()
                emit("ready", appId=APP_ID, title=TITLE, display=type(display).__name__,
                     initialTarget="entry", selectionUnits="Unicode scalar; Utf16/Bytes fields are explicit")
            return False

        window.connect("map-event", mapped)
        window.connect("delete-event", lambda *_: (finish("window-close"), True)[1])
        window.show_all()
        for signum in (signal.SIGINT, signal.SIGTERM):
            GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signum, finish, "signal-" + str(signum))
        threading.Thread(target=read_commands, name="ime-gtk-control", daemon=True).start()
        if not quitting:
            Gtk.main()
        if not quitting:
            finish("gtk-main-ended")
    except BaseException as error:
        exit_code = 1
        emit("error", error=type(error).__name__, message=str(error))
    finally:
        if window is not None:
            window.destroy()
        if log:
            log.close()
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
