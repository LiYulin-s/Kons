#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Forward the real helper's stdout; truncate one actual frame after an explicit gate.

The helper inherits stdin unchanged. No protocol messages are fabricated. The
relay retains the complete selected frame and forwards only two header bytes.
"""
import ctypes
import os
import signal
import subprocess
import sys


def write_all(fd, data):
    view = memoryview(data)
    while view:
        count = os.write(fd, view)
        if count <= 0:
            raise OSError("short relay write")
        view = view[count:]


def read_up_to(fd, size):
    chunks = []
    while size:
        chunk = os.read(fd, size)
        if not chunk:
            break
        chunks.append(chunk)
        size -= len(chunk)
    return b"".join(chunks)


def main():
    gate = os.environ["KONS_IM_RELAY_GATE"]
    evidence = os.environ["KONS_IM_RELAY_EVIDENCE"]
    parent = os.getpid()

    def die_with_parent():
        # Install before exec, then close the fork/prctl parent-death race.
        if ctypes.CDLL(None, use_errno=True).prctl(1, signal.SIGKILL) != 0 or os.getppid() != parent:
            os._exit(125)

    child = subprocess.Popen(sys.argv[1:], stdout=subprocess.PIPE, bufsize=0, preexec_fn=die_with_parent)

    def terminate(signum, _frame):
        raise SystemExit(128 + signum)

    signal.signal(signal.SIGTERM, terminate)
    signal.signal(signal.SIGINT, terminate)
    try:
        while True:
            header = read_up_to(child.stdout.fileno(), 4)
            if not header:
                break
            if len(header) != 4:
                write_all(1, header)
                break
            size = int.from_bytes(header, "big")
            if not 0 < size <= 1048576:
                write_all(1, header)
                break
            body = read_up_to(child.stdout.fileno(), size)
            frame = header + body
            if len(body) != size:
                write_all(1, frame)
                break
            if os.path.exists(gate):
                fd = os.open(evidence, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                try:
                    write_all(fd, frame)
                finally:
                    os.close(fd)
                write_all(1, header[:2])
                os.close(1)
                return 0
            write_all(1, frame)
        return child.wait(timeout=2)
    finally:
        # A repeated termination request must not interrupt owned-child reaping.
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        if child.poll() is None:
            child.terminate()
        try:
            child.wait(timeout=2)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait(timeout=2)
        child.stdout.close()


if __name__ == "__main__":
    sys.exit(main())
