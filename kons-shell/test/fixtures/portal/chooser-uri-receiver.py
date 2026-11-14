#!/usr/bin/python
"""A real %u desktop Exec target, held at a collector barrier before mapping."""
import argparse
import json
import os
import socket
import sys

parser = argparse.ArgumentParser()
parser.add_argument("--collector", required=True)
parser.add_argument("--client", required=True)
parser.add_argument("--app-id", required=True)
parser.add_argument("--log", required=True)
parser.add_argument("uri")
arguments = parser.parse_args()

report = {
    "event": "launched",
    "pid": os.getpid(),
    "parent_pid": os.getppid(),
    "app_id": arguments.app_id,
    "argv": sys.argv[1:],
    "uri": arguments.uri,
    "environment": {name: os.environ.get(name) for name in
                    ("WAYLAND_DISPLAY", "DISPLAY", "XDG_CURRENT_DESKTOP", "XDG_ACTIVATION_TOKEN", "DESKTOP_STARTUP_ID")},
}
with open(arguments.log, "a", encoding="utf-8", buffering=1) as log:
    log.write(json.dumps(report) + "\n")
    os.dup2(log.fileno(), 1)
    os.dup2(log.fileno(), 2)
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as collector:
        collector.settimeout(30)
        collector.connect(arguments.collector)
        collector.sendall(json.dumps(report).encode("utf-8") + b"\n")
        # No native window can exist until the test observes dialog removal and parent focus.
        if collector.recv(1) != b"G":
            raise RuntimeError("The owning test cancelled the URI launch barrier")
    os.execv(arguments.client, (arguments.client, arguments.app_id, "--no-stdin"))
