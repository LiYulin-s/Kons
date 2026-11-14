#!/usr/bin/python
"""Real-frontend media scenarios and an importable JSONL transport.

The runner owns the private bus/runtime, PipeWire + WirePlumber, compositor,
source fixture and UI automation. This helper launches only the real frontend
client and independent consumer. It never starts a media daemon or opens a
PipeWire socket. CLI action events must be answered after the requested real
runner action/event boundary, as {"id": ACTION_ID, "ok": true, "result": {...}}.
All frontend/consumer events are forwarded, and also saved to frontend.jsonl.

Actions: prepare-source, select-source, select-sources, recording-boundary,
resize-source, stop-sharing, unmap-source, kill-core, restart-core, focus-source.
A recording boundary result has integer recording and capture_count. Resize
returns actual pixel width/height. source-identity preparation returns first/
second objects with distinct identity and pixels: [[x,y,[r,g,b]], ...], from
the real source fixture. monitors preparation returns monitors with source,
identity, logical position/size, pixels, and optional physical pixel_size.
Selection actions receive the predicted portal request/session paths. No
acknowledgements are generated inside the fixture.
"""
import argparse
import json
import os
from pathlib import Path
import queue
import signal
import subprocess
import sys
import threading
import time


class MediaHarness:
    """One real host-Registry connection, with waits driven by observed events."""
    def __init__(self, frontend, consumer, app_id, output_dir, emit=None, python="/usr/bin/python", timeout=30):
        if not os.environ.get("DBUS_SESSION_BUS_ADDRESS") or not os.environ.get("XDG_RUNTIME_DIR"):
            raise ValueError("Runner must supply the explicit private D-Bus address and XDG_RUNTIME_DIR")
        self.output_dir = Path(output_dir).resolve()
        self.output_dir.mkdir(parents=True, exist_ok=True)
        self.timeout = timeout
        self.emit = emit
        self.condition = threading.Condition()
        self.events = []
        self.error = None
        self.eof = False
        self.counter = 0
        self.stderr = ""
        self.closed = False
        self.transcript = (self.output_dir / "frontend.jsonl").open("w", encoding="utf-8")
        try:
            self.process = subprocess.Popen(
                [python, os.path.abspath(frontend), "--consumer", os.path.abspath(consumer)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                text=True, encoding="utf-8", errors="strict", close_fds=True)
        except BaseException:
            self.transcript.close()
            raise
        self.reader = threading.Thread(target=self._read, daemon=True)
        self.diagnostics = threading.Thread(target=self._read_stderr, daemon=True)
        self.reader.start()
        self.diagnostics.start()
        try:
            self.ready = self.wait(lambda event: event.get("event") == "ready")
            self.registration = self.call("register", "registered", app_id=app_id)
        except BaseException:
            self.close()
            raise

    def _read(self):
        try:
            for line in self.process.stdout:
                event = json.loads(line)
                if not isinstance(event, dict) or not isinstance(event.get("event"), str):
                    raise ValueError("Frontend client emitted invalid JSONL")
                self.transcript.write(json.dumps(event, separators=(",", ":")) + "\n")
                self.transcript.flush()
                with self.condition:
                    self.events.append(event)
                    self.condition.notify_all()
                if self.emit:
                    self.emit({"event": "frontend", "fact": event})
        except BaseException as error:
            with self.condition:
                self.error = error
                self.condition.notify_all()
        finally:
            self.process.stdout.close()
            with self.condition:
                self.eof = True
                self.condition.notify_all()

    def _read_stderr(self):
        try:
            for line in self.process.stderr:
                self.stderr = (self.stderr + line)[-65536:]
        finally:
            self.process.stderr.close()

    def mark(self):
        with self.condition:
            return len(self.events)

    def wait(self, predicate, after=0, timeout=None, allow_errors=False):
        deadline = time.monotonic() + (self.timeout if timeout is None else timeout)
        index = after
        with self.condition:
            while True:
                while index < len(self.events):
                    event = self.events[index]
                    index += 1
                    if predicate(event):
                        return event
                    if event.get("event") == "error" and not allow_errors:
                        raise AssertionError("Real frontend client error: " + json.dumps(event))
                if self.error:
                    raise RuntimeError("Frontend event reader failed") from self.error
                if self.eof:
                    raise RuntimeError("Frontend client closed before the event boundary: " + self.stderr)
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("Missing media event boundary; transcript: " + str(self.output_dir / "frontend.jsonl"))
                self.condition.wait(remaining)

    def send(self, operation, **arguments):
        self.counter += 1
        command_id = arguments.pop("id", "media_" + str(self.counter))
        command = {"op": operation, "id": command_id, **arguments}
        after = self.mark()
        self.process.stdin.write(json.dumps(command, separators=(",", ":")) + "\n")
        self.process.stdin.flush()
        return {"id": command_id, "after": after}

    def expect(self, command, event, **wait_options):
        return self.wait(lambda value: value.get("event") == event and value.get("id") == command["id"],
                         after=command["after"], **wait_options)

    def call(self, operation, event, **arguments):
        return self.expect(self.send(operation, **arguments), event)

    def request(self, operation, **arguments):
        command = self.send(operation, **arguments)
        response = self.expect(command, "response")
        if response["response"] != 0:
            raise AssertionError("Portal request failed or was cancelled: " + json.dumps(response))
        return response

    def start_session(self, hooks, source="selected", types=3, multiple=False, sources=None):
        self.counter += 1
        session = "session_" + str(self.counter)
        created = self.request("create", session=session)
        selected = self.request("select", session=session, options={"types": types, "multiple": multiple, "cursor_mode": 1})
        command = self.send("start", session=session)
        sent = self.expect(command, "sent")
        selection = {"session": session, "session_path": created["results"]["session_handle"], "request_path": sent["handle"]}
        if multiple:
            if not sources:
                raise ValueError("Multi-source selection requires the actual runner source names")
            selection["sources"] = sources
            choice = hooks("select-sources", selection)
        else:
            selection["source"] = source
            choice = hooks("select-source", selection)
        started = self.expect(command, "response")
        if started["response"] != 0:
            raise AssertionError("Real source selection did not succeed: " + json.dumps(started))
        streams = started["results"]["streams"]
        expected_count = len(sources) if multiple else 1
        if len(streams) != expected_count:
            raise AssertionError("Source request returned " + str(len(streams)) + " streams instead of " + str(expected_count))
        return {"session": session, "path": created["results"]["session_handle"],
                "streams": streams, "serial": streams[0][1]["pipewire-serial"] if len(streams) == 1 else None,
                "selection": choice, "create": created, "select": selected, "start": started}

    def open_remote(self, session):
        event = self.call("open-remote", "remote-opened", session=session["session"])
        if event["origin"] != "frontend-OpenPipeWireRemote" or event["consumer_connected"]:
            raise AssertionError("Remote was not the frontend's unconsumed UnixFd")
        return event

    def consume(self, session, name, frames=6, slow_ms=0, remote=None, timeout_ms=30000, serial=None):
        remote = self.open_remote(session) if remote is None else remote
        # These grants come only from this registered connection's successful
        # frontend Start responses, never from the consumer's registry globals.
        live_grants = {}
        with self.condition:
            for event in self.events:
                if event.get("event") == "response" and event.get("op") == "start" and event["response"] == 0:
                    live_grants[event["session"]] = {
                        "request": event["handle"],
                        "serials": [item[1]["pipewire-serial"] for item in event["results"]["streams"]]}
                elif event.get("event") in ("session-closed", "session-close-returned"):
                    live_grants.pop(event["session"], None)
        required = {item[1]["pipewire-serial"] for item in session["streams"]}
        if session["session"] not in live_grants or set(live_grants[session["session"]]["serials"]) != required:
            raise AssertionError("Selected session has no matching live successful Start grant")
        target_serial = session["serial"] if serial is None else serial
        if target_serial not in required:
            raise AssertionError("Requested consumer target is not a stream from the selected session")
        command = self.send("consume", remote=remote["id"], frames=frames, slow_ms=slow_ms, timeout_ms=timeout_ms,
                            serial=target_serial,
                            output=str(self.output_dir / (name + ".ppm")))
        started = self.expect(command, "consumer-started")
        return {"id": command["id"], "after": command["after"], "started": started,
                "target_serial": target_serial, "required_session_serials": sorted(required),
                "allowed_live_grant_serials": sorted({value for grant in live_grants.values() for value in grant["serials"]}),
                "live_session_grants": live_grants}

    def fact(self, consumer, event, predicate=None, after=None, timeout=None):
        def matches(value):
            return (value.get("event") == "consumer" and value.get("consumer") == consumer["id"] and
                    value.get("fact", {}).get("event") == event and
                    (predicate is None or predicate(value["fact"])))
        return self.wait(matches, after=consumer["after"] if after is None else after, timeout=timeout)["fact"]

    def consumer_exit(self, consumer, success=False, timeout=None):
        event = self.wait(lambda value: value.get("event") == "consumer-exit" and value.get("consumer") == consumer["id"],
                          after=consumer["after"], timeout=timeout)
        summary = event.get("summary")
        if not summary:
            raise AssertionError("Consumer exited without independent validation facts: " + json.dumps(event))
        if event["returncode"] != (0 if summary["ok"] else 2):
            raise AssertionError("Consumer did not exit through its validation/cleanup path: " + json.dumps(event))
        if success and (event["returncode"] != 0 or not summary["ok"] or summary["frames"] < 2):
            raise AssertionError("Independent consumer did not validate frame progression: " + json.dumps(event))
        if summary["ordinary_socket_fallback"]:
            raise AssertionError("Consumer bypassed the restricted frontend remote")
        if summary["serial"] != consumer["target_serial"]:
            raise AssertionError("Independent consumer validated a different target serial: " + json.dumps(event))
        visible = set()
        with self.condition:
            globals_seen = [value["fact"] for value in self.events[consumer["after"]:]
                            if value.get("event") == "consumer" and value.get("consumer") == consumer["id"]
                            and value.get("fact", {}).get("event") == "global"]
        for fact in globals_seen:
            media_class = fact["properties"].get("media.class") or ""
            if media_class.startswith("Audio/"):
                raise AssertionError("Frontend restricted remote exposed an unrelated audio node: " + json.dumps(fact))
            if media_class == "Video/Source" or media_class.startswith("Video/Source/"):
                visible.add(int(fact["properties"]["object.serial"]))
        required = set(consumer["required_session_serials"])
        allowed = set(consumer["allowed_live_grant_serials"])
        # Host Registry is not sandbox proof. Keep the selected session visible
        # and reject every other source unless it has another still-live grant
        # on this same connection; do not require policy to expose that grant.
        if not required <= visible or not visible <= allowed:
            raise AssertionError("Frontend remote source visibility exceeds live grants or omits the selected session: " +
                                 repr(required) + " <= " + repr(visible) + " <= " + repr(allowed))
        event = {**event, "visible_source_serials": sorted(visible),
                 "required_session_serials": sorted(required), "allowed_live_grant_serials": sorted(allowed),
                 "live_session_grants_at_consume": consumer["live_session_grants"], "app_id": self.registration["app_id"],
                 "visibility_expectation": "same-connection-live-grants", "registry_is_sandbox_proof": False}
        return event

    def stop_consumer(self, consumer):
        # An intentionally long-lived consumer cannot complete its frame goal here.
        sent = self.call("stop-consumer", "consumer-stop-sent", consumer=consumer["id"])
        result = self.consumer_exit(consumer)
        if (result["summary"]["reason"] != "interrupted" or result["summary"]["ok"] or
                sent["signal"] != signal.SIGTERM or result["summary"]["termination_signal"] != sent["signal"]):
            raise AssertionError("Consumer did not handle the requested signal and finish cleanup: " + json.dumps(result))
        return result

    def close_session(self, session):
        return self.call("close-session", "session-close-returned", session=session["session"])

    def closed_session(self, session, after):
        return self.wait(lambda value: value.get("event") == "session-closed" and value.get("session") == session["session"],
                         after=after)

    def close(self):
        if self.closed:
            return
        self.closed = True
        try:
            if self.process.poll() is None:
                try:
                    self.send("quit")
                except (BrokenPipeError, OSError):
                    pass
            self.process.stdin.close()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.terminate()
                try:
                    self.process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    self.process.kill()
                    self.process.wait(timeout=5)
            self.reader.join(timeout=5)
            self.diagnostics.join(timeout=5)
        finally:
            self.transcript.close()

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc_value, traceback):
        self.close()


def boundary(hooks, **arguments):
    result = hooks("recording-boundary", arguments)
    for key in ("recording", "capture_count"):
        if isinstance(result.get(key), bool) or not isinstance(result.get(key), int):
            raise AssertionError("Runner recording-boundary must return observed integer " + key)
    return result


def lifecycle_exit(harness, consumer):
    result = harness.consumer_exit(consumer)
    if result["summary"]["reason"] not in ("source-removed", "stream-disconnected", "stream-error", "core-error"):
        raise AssertionError("Consumer did not end at source/core removal: " + json.dumps(result))
    if result["summary"]["ok"] or result["summary"]["termination_signal"] != 0:
        raise AssertionError("Lifecycle consumer did not end at the observed source/core removal: " + json.dumps(result))
    return result


def no_consumer(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "no-consumer"})
    session = harness.start_session(hooks)
    before = boundary(hooks, session=session["session"])
    remote = harness.open_remote(session)
    after = boundary(hooks, session=session["session"])
    if after["recording"] <= before["recording"] or after["capture_count"] != before["capture_count"]:
        raise AssertionError("No-consumer recording either stalled or started a capture: " + repr((before, after)))
    status = harness.call("status", "status")
    if status["consumers"] or status["remotes"][remote["id"]]["state"] != "held":
        raise AssertionError("No-consumer phase secretly launched a consumer")
    consumer = harness.consume(session, "no-consumer", remote=remote)
    first = harness.fact(consumer, "frame")
    completed = harness.consumer_exit(consumer, success=True)
    harness.close_session(session)
    return {"prepared": prepared, "session": session, "before": before, "after": after,
            "held_remote": remote, "first_frame": first, "consumer": completed}


def slow_consumer(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "slow-consumer"})
    session = harness.start_session(hooks)
    consumer = harness.consume(session, "slow-consumer", frames=8, slow_ms=250, timeout_ms=45000)
    held = harness.fact(consumer, "buffer-held")
    before = boundary(hooks, session=session["session"], consumer=consumer["id"])
    after = boundary(hooks, session=session["session"], consumer=consumer["id"])
    if after["recording"] <= before["recording"]:
        raise AssertionError("Compositor recording stalled behind the slow consumer")
    first = harness.fact(consumer, "frame", lambda fact: fact["index"] == held["after_frame"])
    returned = harness.fact(consumer, "buffer-returned", lambda fact: fact["after_frame"] == held["after_frame"])
    if returned["observed_ns"] - first["observed_ns"] < 250_000_000:
        raise AssertionError("Slow consumer did not really withhold a buffer for the requested interval")
    completed = harness.consumer_exit(consumer, success=True, timeout=45)
    harness.close_session(session)
    return {"prepared": prepared, "session": session, "buffer_held": held, "buffer_returned": returned,
            "before": before, "after": after, "consumer": completed}


def resize(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "resize"})
    session = harness.start_session(hooks)
    consumer = harness.consume(session, "resize", frames=1_000_000, timeout_ms=45000)
    first = harness.fact(consumer, "frame")
    mark = harness.mark()
    resized = hooks("resize-source", {"session": session["session"], "old_width": first["width"], "old_height": first["height"]})
    width, height = resized["width"], resized["height"]
    if (width, height) == (first["width"], first["height"]):
        raise AssertionError("Resize action did not change the actual source pixel dimensions")
    changed_format = harness.fact(consumer, "format", lambda fact: fact["generation"] > first["generation"] and
                                 (fact["width"], fact["height"]) == (width, height), after=mark)
    changed_frame = harness.fact(consumer, "frame", lambda fact: fact["generation"] == changed_format["generation"] and
                                (fact["width"], fact["height"]) == (width, height), after=mark)
    if changed_frame["serial"] != first["serial"] or changed_frame["sequence"] <= first["sequence"] or changed_frame["pts_ns"] <= first["pts_ns"]:
        raise AssertionError("Resize changed source identity or reset sequence/PTS")
    stopped = harness.stop_consumer(consumer)
    harness.close_session(session)
    return {"prepared": prepared, "session": session, "first_frame": first, "resize": resized,
            "format": changed_format, "resized_frame": changed_frame, "consumer": stopped}


def stop(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "stop"})
    session = harness.start_session(hooks)
    consumer = harness.consume(session, "stop", frames=1_000_000)
    first = harness.fact(consumer, "frame")
    mark = harness.mark()
    action = hooks("stop-sharing", {"session": session["session"], "session_path": session["path"]})
    closed = harness.closed_session(session, after=mark)
    completed = lifecycle_exit(harness, consumer)
    return {"prepared": prepared, "session": session, "first_frame": first, "action": action,
            "closed": closed, "consumer": completed}


def unmap(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "unmap"})
    session = harness.start_session(hooks, types=2)
    consumer = harness.consume(session, "unmap", frames=1_000_000)
    first = harness.fact(consumer, "frame")
    mark = harness.mark()
    action = hooks("unmap-source", {"session": session["session"]})
    closed = harness.closed_session(session, after=mark)
    completed = lifecycle_exit(harness, consumer)
    return {"prepared": prepared, "session": session, "first_frame": first, "action": action,
            "closed": closed, "consumer": completed}


def core_death(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "core-death"})
    session = harness.start_session(hooks)
    consumer = harness.consume(session, "core-death", frames=1_000_000)
    first = harness.fact(consumer, "frame")
    mark = harness.mark()
    action = hooks("kill-core", {"session": session["session"], "consumer_pid": consumer["started"]["pid"]})
    closed = harness.closed_session(session, after=mark)
    completed = lifecycle_exit(harness, consumer)
    return {"prepared": prepared, "session": session, "first_frame": first, "action": action,
            "closed": closed, "consumer": completed}


def restart(harness, hooks):
    dead = core_death(harness, hooks)
    restarted = hooks("restart-core", {"old_session": dead["session"]["session"]})
    session = harness.start_session(hooks)
    consumer = harness.consume(session, "restart")
    first = harness.fact(consumer, "frame")
    completed = harness.consumer_exit(consumer, success=True)
    if session["path"] == dead["session"]["path"]:
        raise AssertionError("Restart reused the old portal session")
    # object.serial is scoped to a core lifetime; a new core may reuse its value.
    # The dead FD was observed failing and is never substituted with a socket.
    harness.close_session(session)
    return {"before_restart": dead, "restart": restarted, "session": session, "first_frame": first, "consumer": completed}


def ppm_pixels(frame, expected):
    if not frame.get("ppm"):
        raise AssertionError("Selected frame did not retain its actual PPM artifact")
    with open(frame["ppm"], "rb") as image:
        if image.readline() != b"P6\n":
            raise AssertionError("Consumer artifact is not the expected binary PPM")
        width, height = map(int, image.readline().split())
        if image.readline() != b"255\n":
            raise AssertionError("Unexpected PPM channel depth")
        pixels = image.read()
    if (width, height) != (frame["width"], frame["height"]) or len(pixels) != width * height * 3:
        raise AssertionError("Actual PPM dimensions or byte count disagree with libspa frame facts")
    if not expected:
        raise AssertionError("Source identity requires real fixture pixel expectations")
    observed = []
    for x, y, rgb in expected:
        if not 0 <= x < width or not 0 <= y < height:
            raise AssertionError("Expected pixel lies outside the actual capture")
        offset = (y * width + x) * 3
        actual = list(pixels[offset:offset + 3])
        if actual != list(rgb):
            raise AssertionError("Wrong source pixels at " + repr((x, y)) + ": " + repr(actual) + " != " + repr(rgb))
        observed.append([x, y, actual])
    return {"ppm": frame["ppm"], "width": width, "height": height, "pixels": observed}


def source_identity(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "source-identity", "same_title": True, "source_count": 2})
    first_source, second_source = prepared["first"], prepared["second"]
    if first_source["identity"] == second_source["identity"] or first_source["pixels"] == second_source["pixels"]:
        raise AssertionError("Source identity requires two distinct real windows with distinguishable content")
    first_session = harness.start_session(hooks, source="first", types=2)
    first_consumer = harness.consume(first_session, "identity-first", frames=3)
    first_frame = harness.fact(first_consumer, "frame")
    first_pixels = ppm_pixels(first_frame, first_source["pixels"])
    first_exit = harness.consumer_exit(first_consumer, success=True)
    focus = hooks("focus-source", {"source": "second", "identity": second_source["identity"]})
    # A fresh restricted remote to the SAME session must retain its original
    # window identity after focus changes, even when another window has its title.
    retained_consumer = harness.consume(first_session, "identity-retained", frames=3)
    retained_frame = harness.fact(retained_consumer, "frame")
    retained_pixels = ppm_pixels(retained_frame, first_source["pixels"])
    retained_exit = harness.consumer_exit(retained_consumer, success=True)
    second_session = harness.start_session(hooks, source="second", types=2)
    second_consumer = harness.consume(second_session, "identity-second", frames=3)
    second_frame = harness.fact(second_consumer, "frame")
    second_pixels = ppm_pixels(second_frame, second_source["pixels"])
    second_exit = harness.consumer_exit(second_consumer, success=True)
    if first_session["serial"] == second_session["serial"] or retained_frame["serial"] != first_session["serial"]:
        raise AssertionError("Distinct live sources were aliased or the retained session retargeted")
    harness.close_session(first_session)
    harness.close_session(second_session)
    return {"prepared": prepared, "first_session": first_session, "second_session": second_session, "focus": focus,
            "first_pixels": first_pixels, "retained_pixels": retained_pixels, "second_pixels": second_pixels,
            "consumers": [first_exit, retained_exit, second_exit]}


def monitor_stream(properties, monitor):
    if properties.get("source_type") != 1:
        raise AssertionError("Monitor selection did not return MONITOR source_type")
    if list(properties.get("position", [])) != list(monitor["position"]) or list(properties.get("size", [])) != list(monitor["size"]):
        raise AssertionError("Monitor stream logical position/size differ from actual source inventory: " +
                             repr((properties, monitor)))


def monitor_frame(frame, monitor):
    dimensions = monitor.get("pixel_size", monitor["size"])
    if [frame["width"], frame["height"]] != list(dimensions):
        raise AssertionError("Monitor's real frame dimensions differ from its physical output size")
    return ppm_pixels(frame, monitor["pixels"])


def monitors(harness, hooks):
    prepared = hooks("prepare-source", {"scenario": "monitors"})
    inventory = prepared["monitors"]
    if not inventory or len({item["identity"] for item in inventory}) != len(inventory):
        raise AssertionError("Monitor scenario requires the actual nonempty output inventory with distinct identities")
    singles = []
    for index, monitor in enumerate(inventory):
        session = harness.start_session(hooks, source=monitor["source"], types=1)
        monitor_stream(session["streams"][0][1], monitor)
        consumer = harness.consume(session, "monitor-single-" + str(index), frames=3)
        frame = harness.fact(consumer, "frame")
        pixels = monitor_frame(frame, monitor)
        completed = harness.consumer_exit(consumer, success=True)
        harness.close_session(session)
        singles.append({"monitor": monitor, "session": session, "frame": frame, "pixels": pixels, "consumer": completed})
    result = {"prepared": prepared, "single_output_sessions": singles}
    if len(inventory) < 2:
        result["multiple_outputs"] = {"applicable": False, "observed_output_count": len(inventory)}
        return result
    session = harness.start_session(hooks, types=1, multiple=True, sources=[item["source"] for item in inventory])
    serials = [item[1]["pipewire-serial"] for item in session["streams"]]
    if len(set(serials)) != len(inventory):
        raise AssertionError("Multi-monitor Start aliased distinct output serials")
    remaining = list(inventory)
    captured = []
    for index, (node_id, properties) in enumerate(session["streams"]):
        candidates = [monitor for monitor in remaining
                      if list(properties.get("position", [])) == list(monitor["position"])
                      and list(properties.get("size", [])) == list(monitor["size"])]
        if not candidates:
            raise AssertionError("Multi-monitor Start returned an output outside the actual selected inventory")
        consumer = harness.consume(session, "monitor-multiple-" + str(index), frames=3, serial=properties["pipewire-serial"])
        frame = harness.fact(consumer, "frame")
        matched = []
        for monitor in candidates:
            try:
                pixels = monitor_frame(frame, monitor)
            except AssertionError:
                continue
            matched.append((monitor, pixels))
        if len(matched) != 1:
            raise AssertionError("Actual multi-monitor frame pixels do not uniquely identify a selected output")
        monitor, pixels = matched[0]
        monitor_stream(properties, monitor)
        remaining.remove(monitor)
        completed = harness.consumer_exit(consumer, success=True)
        captured.append({"monitor": monitor, "node_id": node_id, "properties": properties,
                         "frame": frame, "pixels": pixels, "consumer": completed})
    if remaining:
        raise AssertionError("Multi-monitor session omitted an actual selected output")
    harness.close_session(session)
    result["multiple_outputs"] = {"applicable": True, "session": session, "captures": captured}
    return result


SCENARIOS = {"no-consumer": no_consumer, "slow-consumer": slow_consumer, "resize": resize, "stop": stop,
             "unmap": unmap, "core-death": core_death, "restart": restart, "source-identity": source_identity,
             "monitors": monitors}


class RunnerActions:
    """Bounded JSONL rendezvous with real runner-owned compositor/process actions."""
    def __init__(self, emit, timeout):
        self.emit = emit
        self.timeout = timeout
        self.responses = queue.Queue()
        self.counter = 0
        threading.Thread(target=self.read, daemon=True).start()

    def read(self):
        try:
            for line in sys.stdin:
                self.responses.put(json.loads(line))
        except BaseException as error:
            self.responses.put(error)
        finally:
            self.responses.put(EOFError("Runner action channel closed"))

    def __call__(self, action, arguments):
        self.counter += 1
        action_id = "action_" + str(self.counter)
        self.emit({"event": "action", "id": action_id, "action": action, "arguments": arguments})
        try:
            response = self.responses.get(timeout=self.timeout)
        except queue.Empty as error:
            raise TimeoutError("Runner did not complete the real " + action + " boundary") from error
        if isinstance(response, BaseException):
            raise response
        if not isinstance(response, dict) or response.get("id") != action_id or response.get("ok") is not True:
            raise AssertionError("Runner action failed or answered a different boundary: " + repr(response))
        result = response.get("result")
        if not isinstance(result, dict):
            raise AssertionError("Runner action must return its observed facts as an object")
        self.emit({"event": "action-completed", "id": action_id, "action": action, "result": result,
                   "observed_ns": time.monotonic_ns()})
        return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--frontend", default=str(Path(__file__).with_name("media-frontend-client.py")))
    parser.add_argument("--consumer", required=True)
    parser.add_argument("--app-id", required=True)
    parser.add_argument("--output-dir", required=True)
    parser.add_argument("--scenario", required=True, choices=tuple(SCENARIOS))
    parser.add_argument("--python", default="/usr/bin/python")
    parser.add_argument("--timeout", type=float, default=45)
    args = parser.parse_args()
    lock = threading.Lock()

    def emit(value):
        with lock:
            print(json.dumps(value, ensure_ascii=True, separators=(",", ":")), flush=True)

    try:
        actions = RunnerActions(emit, args.timeout)
        with MediaHarness(args.frontend, args.consumer, args.app_id, args.output_dir,
                          emit=emit, python=args.python, timeout=args.timeout) as harness:
            result = SCENARIOS[args.scenario](harness, actions)
            audit = harness.call("audit", "audit")
            emit({"event": "scenario-complete", "scenario": args.scenario, "result": result, "audit": audit})
        return 0
    except BaseException as error:
        emit({"event": "scenario-error", "scenario": args.scenario, "error": type(error).__name__, "message": str(error)})
        return 1


if __name__ == "__main__":
    sys.exit(main())
