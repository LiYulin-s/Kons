#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Run real input-method acceptance on owned headless EGL or nested Wayland.

Always builds/stages the private helper and installDist, then runs the gated
InputMethodNativeSmokeTest with --rerun. Missing, stale, skipped or failed JUnit
results are failures. --interactive additionally opens the installed compositor
and both toolkit fixtures; a normal manual-session exit is not matrix evidence.
No portal frontend, PipeWire/session manager or system input method is started.

Native-test contract: KONS_IME_ARTIFACTS is the persistent run directory;
KONS_IME_FIXTURES, KONS_IME_GTK_PYTHON and KONS_IME_CHROMIUM are absolute paths.
Tests must replace WAYLAND_DISPLAY with their new Kons socket only in client
environments. In nested mode the compositor retains the parent's display and
runtime. GTK clients require GDK_BACKEND=wayland GTK_IM_MODULE=wayland. Chromium
clients must use their own profile and the flags in chromium_command below.
"""

import argparse
import datetime
import hashlib
import http.server
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import shlex
import signal
import stat
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

REPO = Path(__file__).resolve().parent.parent
FIXTURES = REPO / "kons-shell/test/fixtures/inputmethod"
RUNTIME = REPO / "fcitx5/build/runtime"
INSTALL = REPO / "kons-shell/build/install/kons-shell"
TEST_CLASS = "uk.yurin.kons.shell.InputMethodNativeSmokeTest"
TEST_RESULT = REPO / "kons-shell/build/test-results/test" / f"TEST-{TEST_CLASS}.xml"
PROTOCOLS = (
    "stable/xdg-shell/xdg-shell.xml",
    "unstable/xdg-foreign/xdg-foreign-unstable-v2.xml",
    "staging/xdg-activation/xdg-activation-v1.xml",
    "unstable/text-input/text-input-unstable-v3.xml",
)


class SmokeFailure(RuntimeError):
    pass


class Child:
    """Only this runner's new process group is ever signalled."""

    def __init__(self, command, environment, log, input_pipe=False):
        self.command = [str(value) for value in command]
        self.log = Path(log)
        self.output = self.log.open("wb")
        try:
            self.process = subprocess.Popen(
                self.command, cwd=REPO, env=environment,
                stdin=subprocess.PIPE if input_pipe else subprocess.DEVNULL,
                stdout=self.output, stderr=subprocess.STDOUT, start_new_session=True)
        except BaseException:
            self.output.close()
            raise

    def check(self):
        code = self.process.poll()
        if code is not None:
            raise SmokeFailure(f"Owned process exited ({code}): {self.command}; log={self.log}")

    def stop(self):
        try:
            # The leader may already have exited while an owned descendant is
            # still in its process group. Never use a name-based kill command.
            try:
                os.killpg(self.process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait(timeout=10)
            deadline = time.monotonic() + 5
            while True:
                try:
                    os.killpg(self.process.pid, 0)
                except ProcessLookupError:
                    break
                if time.monotonic() >= deadline:
                    try:
                        os.killpg(self.process.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    break
                time.sleep(0.05)
        finally:
            if self.process.stdin is not None:
                self.process.stdin.close()
            self.output.close()


def capture(command, environment, timeout=30):
    process = subprocess.Popen([str(value) for value in command], cwd=REPO, env=environment,
                               stdin=subprocess.DEVNULL, text=True, stdout=subprocess.PIPE,
                               stderr=subprocess.PIPE, start_new_session=True)
    try:
        stdout, stderr = process.communicate(timeout=timeout)
    except BaseException:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.communicate(timeout=10)
        raise
    if process.returncode:
        raise SmokeFailure(f"Command failed ({process.returncode}): {command}\n{stderr}\n{stdout}")
    return stdout


def run(command, environment, log, require_success=True):
    print("Running:", " ".join(str(value) for value in command), flush=True)
    child = Child(command, environment, log)
    try:
        code = child.process.wait()
        if code and require_success:
            raise SmokeFailure(f"Command failed ({code}); full output: {child.log}")
        return code
    finally:
        child.stop()


def wait_until(description, probe, children, timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        for child in children:
            child.check()
        value = probe()
        if value:
            return value
        if time.monotonic() >= deadline:
            raise SmokeFailure(f"Timed out waiting for {description}")
        time.sleep(0.05)


def clean_environment(original):
    environment = original.copy()
    for key in list(environment):
        if (key.startswith(("WLR_", "FCITX", "IBUS", "LIBIME_", "SKIP_FCITX_", "KONS_IME_",
                            "GTK_IM_MODULE", "CHROMIUM_", "CHROME_"))
                or (key.startswith("KONS_") and ("NATIVE" in key or "SMOKE" in key))
                or key in {"KONS_SIZING_CLIENT", "KONS_SPA_POD_FIXTURE", "KONS_PIPEWIRE_CONTROL_SOCKET",
                           "KONS_PORTAL_PREFIX", "KONS_SESSION_READY_FILE", "WAYLAND_SOCKET", "DISPLAY",
                           "DBUS_SESSION_BUS_ADDRESS", "DBUS_SESSION_BUS_PID", "DBUS_STARTER_ADDRESS",
                           "DBUS_STARTER_BUS_TYPE", "AT_SPI_BUS_ADDRESS", "XDG_DESKTOP_PORTAL_DIR",
                           "GTK_MODULES", "GTK_PATH", "QT_IM_MODULE", "QT_IM_MODULES", "INPUT_METHOD",
                           "IMSETTINGS_MODULE", "XIM", "XIM_PROGRAM", "CLUTTER_IM_MODULE", "SDL_IM_MODULE",
                           "XMODIFIERS", "GDK_BACKEND", "GIO_EXTRA_MODULES", "GIO_USE_VFS", "GTK_USE_PORTAL",
                           "LD_LIBRARY_PATH", "LD_PRELOAD", "LD_AUDIT"}):
            environment.pop(key, None)
    return environment


def select_jdk(environment, artifacts):
    if not environment.get("JAVA_HOME"):
        default_jdk = Path("/usr/lib/jvm/java-27-openjdk")
        if (default_jdk / "bin/java").is_file():
            environment["JAVA_HOME"] = str(default_jdk)
        else:
            raise SmokeFailure("Select JDK 27 with JAVA_HOME (for example /usr/lib/jvm/java-27-openjdk)")
    home = Path(environment["JAVA_HOME"]).resolve()
    for name in ("java", "javac"):
        if not os.access(home / "bin" / name, os.X_OK):
            raise SmokeFailure(f"A complete JDK 27 is required: {home}/bin/{name}; select JDK 27 with JAVA_HOME")
    java = capture([home / "bin/java", "--version"], environment)
    javac = capture([home / "bin/javac", "--version"], environment)
    if not re.match(r"^\S+ 27(?:[.\s+-]|$)", java) or not re.match(r"^javac 27(?:[.\s+-]|$)", javac):
        raise SmokeFailure(f"JDK 27 is required, selected JAVA_HOME={home}: {java.strip()}; {javac.strip()}")
    environment["JAVA_HOME"] = str(home)
    environment["PATH"] = str(home / "bin") + os.pathsep + environment.get("PATH", os.defpath)
    (artifacts / "jdk-version.txt").write_text(java + javac, encoding="utf-8")


def prerequisites(environment, backend):
    commands = ("bash", "dbus-daemon", "dbus-send", "cc", "pkg-config", "wayland-scanner", "fc-list", "ldd")
    found = {name: shutil.which(name, path=environment.get("PATH")) for name in commands}
    chromium = next((path for name in ("chromium", "chromium-browser")
                     if (path := shutil.which(name, path=environment.get("PATH")))), None)
    missing = [name for name, path in found.items() if path is None]
    if chromium is None:
        missing.append("Chromium (chromium or chromium-browser)")
    if missing:
        raise SmokeFailure("Missing input-method acceptance prerequisites: " + ", ".join(missing))
    if backend == "wayland":
        runtime, display = environment.get("XDG_RUNTIME_DIR"), environment.get("WAYLAND_DISPLAY")
        if not runtime or not display:
            raise SmokeFailure("Nested Wayland requires the parent's XDG_RUNTIME_DIR and WAYLAND_DISPLAY")
        socket = Path(display) if Path(display).is_absolute() else Path(runtime) / display
        if not socket.exists() or not stat.S_ISSOCK(socket.stat().st_mode):
            raise SmokeFailure(f"The parent Wayland socket is unavailable: {socket}")
    capture(["pkg-config", "--exists", "wayland-client", "wayland-server", "wayland-protocols", "xkbcommon", "libdrm", "pixman-1", "egl", "glesv2", "gbm", "libinput", "libseat", "libdisplay-info", "hwdata"], environment)
    protocols = Path(capture(["pkg-config", "--variable=pkgdatadir", "wayland-protocols"], environment).strip())
    required = [protocols / path for path in PROTOCOLS]
    for package, header in (("wayland-client", "wayland-client.h"), ("xkbcommon", "xkbcommon/xkbcommon.h"),
                            ("egl", "EGL/egl.h"), ("glesv2", "GLES2/gl2.h")):
        directory = capture(["pkg-config", "--variable=includedir", package], environment).strip()
        flags = shlex.split(capture(["pkg-config", "--cflags-only-I", package], environment))
        directories = ([directory] if directory else []) + [flag[2:] for flag in flags if flag.startswith("-I")]
        path = next((Path(candidate) / header for candidate in directories if (Path(candidate) / header).is_file()), None)
        if path is None:
            raise SmokeFailure(f"Missing {package} development header {header}; searched: {directories}")
        required.append(path)
    required += [FIXTURES / "gtk-client.py", FIXTURES / "browser.html"]
    absent = [str(path) for path in required if not path.is_file() or path.stat().st_size == 0]
    if absent:
        raise SmokeFailure("Missing protocol/header/fixture files: " + ", ".join(absent))
    python_candidates = list(dict.fromkeys(str(Path(path).resolve()) for path in
                             (sys.executable, shutil.which("python3", path=environment.get("PATH")),
                              "/usr/bin/python3", "/usr/bin/python") if path and os.access(path, os.X_OK)))
    gtk_python, python_errors = None, []
    gtk_probe = ("import gi; gi.require_version('Gtk','3.0'); gi.require_version('Gdk','3.0'); "
                 "from gi.repository import Gtk,Gdk,GLib,Pango; "
                 "print('GTK',Gtk.get_major_version(),Gtk.get_minor_version(),Gtk.get_micro_version())")
    for candidate in python_candidates:
        try:
            gtk_version = capture([candidate, "-c", gtk_probe], environment).strip()
            gtk_python = candidate
            break
        except SmokeFailure as error:
            python_errors.append(str(error))
    if gtk_python is None:
        raise SmokeFailure("Python GI with GTK 3, Gdk, GLib and Pango is required:\n" + "\n".join(python_errors))
    fonts = {}
    for label, pattern in (("Latin", ":lang=en"), ("Chinese", ":lang=zh-cn"), ("Emoji", ":charset=1f600")):
        files = capture(["fc-list", "--format=%{file}\\n", pattern], environment).splitlines()
        fonts[label] = next((str(Path(path).resolve()) for path in files if Path(path).is_file()), None)
        if fonts[label] is None:
            raise SmokeFailure(f"No installed {label} font covers {pattern}; install real fonts before acceptance")
    return {"commands": found, "chromium": str(Path(chromium).resolve()), "gtk_python": gtk_python,
            "gtk_version": gtk_version, "protocol_directory": str(protocols), "fonts": fonts}


def digest(path):
    value = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            value.update(chunk)
    return value.hexdigest()


def require_file(prefix, relative):
    path = prefix / relative
    if not path.is_file() or path.stat().st_size == 0 or not path.resolve().is_relative_to(prefix.resolve()):
        raise SmokeFailure(f"Missing, empty or non-private staged resource: {path}")
    return path


def staged_runtime(prefix, environment, artifacts, label):
    lock_path = REPO / "fcitx5/sources.lock.json"
    lock = json.loads(lock_path.read_text(encoding="utf-8"))
    if require_file(prefix, ".staged").read_text().strip() != digest(lock_path):
        raise SmokeFailure(f"Staged helper does not match the pinned source lock: {prefix}")
    if digest(require_file(prefix, "share/kons/fcitx5/sources.lock.json")) != digest(lock_path):
        raise SmokeFailure(f"Packaged source lock differs from this checkout: {prefix}")
    manifest_path = require_file(prefix, "share/kons/fcitx5/runtime-manifest.json")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    files = manifest.get("files")
    if manifest.get("formatVersion") != 1 or not isinstance(files, dict) or not files:
        raise SmokeFailure(f"Invalid private runtime manifest: {manifest_path}")
    for relative, expected in files.items():
        name = PurePosixPath(relative)
        if name.is_absolute() or ".." in name.parts or str(name) != relative or not re.fullmatch(r"[0-9a-f]{64}", str(expected)):
            raise SmokeFailure(f"Unsafe or invalid runtime manifest entry: {relative}")
        if digest(require_file(prefix, relative)) != expected:
            raise SmokeFailure(f"Staged resource checksum mismatch: {prefix / relative}")
    resources = ["bin/kons-fcitx5", "share/kons/kons-im-v1.json", "share/kons/fcitx5/system-dependencies.json",
                 "share/libime/sc.dict", "share/libime/extb.dict", "lib/libime/zh_CN.lm", "lib/libime/zh_CN.lm.predict",
                 "share/fcitx5/inputmethod/pinyin.conf", "share/fcitx5/inputmethod/shuangpin.conf",
                 "share/fcitx5/spell/en_dict.fscd", "share/fcitx5/pinyin/chaizi.dict",
                 "share/fcitx5/pinyinhelper/py_stroke.mb", "share/fcitx5/pinyinhelper/py_table.mb",
                 "share/fcitx5/punctuation/punc.mb.zh_CN", "share/fcitx5/chttrans/gbks2t.tab",
                 "share/fcitx5/unicode/charselectdata", "share/licenses/kons/LICENSE", "share/licenses/kons/THIRD_PARTY_NOTICES"]
    resources += [f"lib/lib{name}.so" for name in ("Fcitx5Core", "Fcitx5Config", "Fcitx5Utils", "IMECore", "IMEPinyin", "IMETable")]
    resources += [f"share/locale/zh_CN/LC_MESSAGES/{domain}.mo" for domain in ("fcitx5", "fcitx5-chinese-addons", "fcitx5-android")]
    for addon in lock["addons"]:
        resources += [f"lib/fcitx5/lib{addon}.so", f"share/fcitx5/addon/{addon}.conf"]
        manifest_text = require_file(prefix, f"share/fcitx5/addon/{addon}.conf").read_text(encoding="utf-8")
        if not re.search(rf"^Library=lib{re.escape(addon)}$", manifest_text, re.MULTILINE):
            raise SmokeFailure(f"Uncontrolled addon library reference: {prefix}: {addon}")
    installed_addons = {path.stem for path in (prefix / "share/fcitx5/addon").glob("*.conf")}
    if installed_addons != set(lock["addons"]):
        raise SmokeFailure(f"Staged addon allowlist mismatch: {prefix}: {sorted(installed_addons)}")
    for profile, dictionary in (("cangjie", "cj"), ("db", "db"), ("erbi", "erbi"), ("qxm", "qxm"),
                                ("wanfeng", "wanfeng"), ("wbpy", "wbpy"), ("wbx", "wbx"), ("zrm", "zrm")):
        resources += [f"share/fcitx5/table/{dictionary}.main.dict", f"share/fcitx5/inputmethod/{profile}.conf"]
        text = require_file(prefix, f"share/fcitx5/inputmethod/{profile}.conf").read_text(encoding="utf-8")
        if not re.search(rf"^File=table/{dictionary}\.main\.dict$", text, re.MULTILINE):
            raise SmokeFailure(f"Table profile escaped its private dictionary: {prefix}: {profile}")

    def opencc_references(node):
        if isinstance(node, dict):
            for key, value in node.items():
                if key in ("file", "dict_path", "model_path"):
                    relative = PurePosixPath(value)
                    if relative.is_absolute() or ".." in relative.parts:
                        raise SmokeFailure(f"OpenCC resource escapes the staged runtime: {value}")
                    require_file(prefix, "share/opencc/" + value)
                else:
                    opencc_references(value)
        elif isinstance(node, list):
            for item in node:
                opencc_references(item)

    for name in ("s2t.json", "t2s.json", "s2tw.json", "tw2s.json"):
        require_file(prefix, "share/opencc/" + name)
    for path in (prefix / "share/opencc").glob("*.json"):
        opencc_references(json.loads(path.read_text(encoding="utf-8")))
    for relative in resources:
        require_file(prefix, relative)
        if relative not in files:
            raise SmokeFailure(f"Required runtime resource has no manifest digest: {prefix / relative}")
    if not os.access(prefix / "bin/kons-fcitx5", os.X_OK):
        raise SmokeFailure(f"The staged helper is not executable: {prefix / 'bin/kons-fcitx5'}")
    linkage = []
    binaries = {require_file(prefix, relative).resolve() for relative in resources
                if relative == "bin/kons-fcitx5" or relative.endswith(".so")}
    for binary in sorted(binaries):
        output = capture(["ldd", binary], environment)
        linkage.append(f"{binary}:\n{output}")
        if "not found" in output:
            raise SmokeFailure(f"Unresolved native helper dependency: {binary}\n{output}")
    (artifacts / f"{label}-linkage.log").write_text("\n".join(linkage), encoding="utf-8")
    return {"prefix": str(prefix), "manifest_sha256": digest(manifest_path), "verified_files": len(files)}


def isolated_environment(root, backend, outputs, original, requirements, artifacts):
    environment = clean_environment(original)
    for name, directory in (("HOME", "home"), ("XDG_CONFIG_HOME", "config"), ("XDG_DATA_HOME", "data"),
                            ("XDG_CACHE_HOME", "cache"), ("XDG_STATE_HOME", "state")):
        path = root / directory
        path.mkdir(mode=0o700)
        environment[name] = str(path)
    runtime = root / "runtime"
    runtime.mkdir(mode=0o700)
    if backend == "headless":
        environment["XDG_RUNTIME_DIR"] = str(runtime)
        environment.pop("WAYLAND_DISPLAY", None)
        environment["WLR_HEADLESS_OUTPUTS"] = str(outputs)
        environment["WLR_RENDERER_ALLOW_SOFTWARE"] = "1"  # Mesa EGL/GLES, never a pixman/fake renderer.
    else:
        environment["XDG_RUNTIME_DIR"] = original["XDG_RUNTIME_DIR"]
        environment["WAYLAND_DISPLAY"] = original["WAYLAND_DISPLAY"]
        environment["WLR_WL_OUTPUTS"] = str(outputs)
    environment.update(WLR_BACKENDS=backend, WLR_RENDERER="gles2", XDG_CURRENT_DESKTOP="Kons",
                       XDG_CONFIG_DIRS="", XDG_DATA_DIRS=f"{INSTALL}/share:/usr/local/share:/usr/share",
                       GDK_BACKEND="wayland", GTK_IM_MODULE="wayland", GTK_USE_PORTAL="0", GIO_USE_VFS="local",
                       NO_AT_BRIDGE="1", KONS_IME_NATIVE_SMOKE="1", KONS_IME_ARTIFACTS=str(artifacts),
                       KONS_IME_FIXTURES=str(FIXTURES), KONS_IME_GTK_PYTHON=requirements["gtk_python"],
                       KONS_IME_CHROMIUM=requirements["chromium"])
    return environment


def bus_configuration(root, environment):
    # Explicit empty activation directory: no host systemd, portal or IM daemon
    # can be auto-started by GTK/Chromium on this owned session bus.
    services = root / "dbus-services"
    services.mkdir(mode=0o700)
    address = f"unix:path={root}/runtime/bus"
    environment["DBUS_SESSION_BUS_ADDRESS"] = address
    text = ("<busconfig><type>session</type><listen>" + escape(address) + "</listen><auth>EXTERNAL</auth>"
            "<servicedir>" + escape(str(services)) + "</servicedir>"
            '<policy context="default"><allow user="*"/><allow own="*"/><allow send_destination="*"/>'
            '<allow receive_sender="*"/></policy></busconfig>\n')
    path = root / "runtime/bus.conf"
    path.write_text(text, encoding="utf-8")
    return path


def assert_test_results(started, artifacts):
    if not TEST_RESULT.is_file() or TEST_RESULT.stat().st_mtime_ns < started:
        raise SmokeFailure(f"Missing fresh native test result: {TEST_RESULT}")
    shutil.copy2(TEST_RESULT, artifacts / TEST_RESULT.name)
    suite = ET.parse(TEST_RESULT).getroot()
    counts = {key: int(suite.attrib.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
    cases = suite.findall("testcase")
    if (suite.tag != "testsuite" or suite.attrib.get("name") != TEST_CLASS or counts["tests"] < 1
            or len(cases) != counts["tests"] or any(counts[key] for key in ("failures", "errors", "skipped"))
            or any(case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped"))):
        raise SmokeFailure(f"Explicit native acceptance must not be missing, fail or skip: {TEST_CLASS}: {counts}")
    return {"class": TEST_CLASS, **counts, "cases": [case.attrib["name"] for case in cases], "result": str(TEST_RESULT)}


def chromium_command(executable, profile, url):
    return [executable, "--ozone-platform=wayland", "--enable-wayland-ime", "--wayland-text-input-version=3",
            f"--user-data-dir={profile}", "--no-first-run", "--no-default-browser-check", "--password-store=basic",
            "--use-gl=angle", "--use-angle=gles", "--disable-features=Vulkan", "--enable-logging=stderr", url]


class BrowserPage(http.server.ThreadingHTTPServer):
    daemon_threads = False

    def __init__(self, artifacts):
        self.html = (FIXTURES / "browser.html").read_bytes()
        self.events = (artifacts / "chromium-events.jsonl").open("w", encoding="utf-8")
        self.lock = threading.Lock()
        super().__init__(("127.0.0.1", 0), BrowserRequest)

    def server_close(self):
        super().server_close()
        with self.lock:
            self.events.close()


class BrowserRequest(http.server.BaseHTTPRequestHandler):
    def setup(self):
        super().setup()
        self.connection.settimeout(5)

    def do_GET(self):
        if self.path.split("?", 1)[0] != "/browser.html":
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(self.server.html)))
        self.end_headers()
        self.wfile.write(self.server.html)

    def do_POST(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if self.path != "/events" or length < 1 or length > 1048576:
                raise ValueError("Invalid browser evidence path or body length")
            value = json.loads(self.rfile.read(length))
            if not isinstance(value, dict) or not isinstance(value.get("event"), str):
                raise ValueError("Expected a browser evidence event")
        except (UnicodeDecodeError, ValueError) as error:
            self.send_error(400, str(error))
            return
        with self.server.lock:
            self.server.events.write(json.dumps({"receivedTimeNs": time.time_ns(), **value}, ensure_ascii=True) + "\n")
            self.server.events.flush()
        self.send_response(204)
        self.end_headers()

    def log_message(self, format, *args):
        pass


def interactive_session(environment, requirements, artifacts, root):
    session = Child([INSTALL / "bin/kons-shell"], environment, artifacts / "interactive-session.log")
    clients = []
    server, server_thread = None, None
    try:
        def display_ready():
            text = session.log.read_text(encoding="utf-8", errors="replace")
            match = re.search(r"^WAYLAND_DISPLAY=([A-Za-z0-9_.-]+)$", text, re.MULTILINE)
            return match.group(1) if match else None

        display = wait_until("the installed compositor's own Wayland socket", display_ready, [session])
        client_environment = environment.copy()
        client_environment["WAYLAND_DISPLAY"] = display
        clients.append(Child([requirements["gtk_python"], FIXTURES / "gtk-client.py", "--log", artifacts / "gtk-events.jsonl"],
                             client_environment, artifacts / "gtk.log", input_pipe=True))
        server = BrowserPage(artifacts)
        server_thread = threading.Thread(target=server.serve_forever, name="ime-browser-fixture", daemon=True)
        server_thread.start()
        profile = root / "chromium"
        profile.mkdir(mode=0o700)
        url = f"http://127.0.0.1:{server.server_port}/browser.html?report=/events"
        clients.append(Child(chromium_command(requirements["chromium"], profile, url), client_environment,
                             artifacts / "chromium.log"))
        print(f"Private Kons display: {display}; GTK Entry/TextView and Chromium textarea are real clients.", flush=True)
        print("Use physical input/OSK and the input-method selector. Close Kons to finish. Manual results are not inferred.", flush=True)
        while session.process.poll() is None:
            for client in clients:
                client.check()
            time.sleep(0.1)
        if session.process.returncode:
            raise SmokeFailure(f"Installed compositor failed ({session.process.returncode}); log={session.log}")
        return {"status": "ended", "display": display, "acceptance": "manual observations are not inferred from exit"}
    finally:
        cleanup_errors = []
        for child in [*reversed(clients), session]:
            try:
                child.stop()
            except BaseException as error:
                cleanup_errors.append(error)
        if server:
            try:
                if server_thread and server_thread.is_alive():
                    server.shutdown()
                server.server_close()
            except BaseException as error:
                cleanup_errors.append(error)
        if server_thread:
            server_thread.join(timeout=10)
            if server_thread.is_alive():
                cleanup_errors.append(SmokeFailure("The owned browser fixture server did not stop"))
        if cleanup_errors:
            raise SmokeFailure("Interactive cleanup failed: " + "; ".join(str(error) for error in cleanup_errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backend", choices=("headless", "wayland"), default="headless")
    parser.add_argument("--outputs", type=int, default=2)
    parser.add_argument("--interactive", action="store_true", help="after automated acceptance, open the installed nested desktop and toolkit clients")
    args = parser.parse_args()
    if args.outputs < 1:
        parser.error("--outputs must be positive")
    if args.interactive and args.backend != "wayland":
        parser.error("--interactive requires --backend=wayland so the real clients are visible")
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    artifacts = REPO / "build/native-smoke/input-method" / f"runner-{stamp}-{os.getpid()}"
    artifacts.mkdir(parents=True)
    (artifacts.parent / "runner-latest.txt").write_text(str(artifacts) + "\n", encoding="utf-8")
    report = {"backend": args.backend, "outputs": args.outputs, "status": "running", "tests": [],
              "interactive": {"status": "not-requested"}, "artifacts": str(artifacts)}
    environment = clean_environment(os.environ)
    root, bus = None, None
    status = 1
    try:
        select_jdk(environment, artifacts)
        requirements = prerequisites(environment, args.backend)
        report["prerequisites"] = requirements
        # No private user profile/config tree exists until build and the full
        # staged-resource validation succeed. Neither command starts the helper.
        run([REPO / "gradlew", "--no-daemon", ":fcitx5:stageFcitxRuntime", ":kons-shell:installDist"],
            environment, artifacts / "stage-install.log")
        report["runtime"] = staged_runtime(RUNTIME, environment, artifacts, "stage")
        report["installed_runtime"] = staged_runtime(INSTALL / "libexec/kons-fcitx5", environment, artifacts, "installed")
        if not os.access(INSTALL / "bin/kons-shell", os.X_OK):
            raise SmokeFailure(f"The installed Kons launcher is not executable: {INSTALL / 'bin/kons-shell'}")
        root = Path(tempfile.mkdtemp(prefix="kons-ime-smoke-"))
        environment = isolated_environment(root, args.backend, args.outputs, environment, requirements, artifacts)
        config = bus_configuration(root, environment)
        bus = Child(["dbus-daemon", f"--config-file={config}", "--nofork", "--nopidfile"], environment, artifacts / "bus.log")

        def bus_ready():
            try:
                return capture(["dbus-send", "--session", "--print-reply", "--dest=org.freedesktop.DBus",
                                "/org/freedesktop/DBus", "org.freedesktop.DBus.GetId"], environment, 2)
            except (SmokeFailure, subprocess.TimeoutExpired):
                return None

        wait_until("the private non-activating session bus", bus_ready, [bus])
        started = time.time_ns()
        code = run([REPO / "gradlew", "--no-daemon", ":kons-shell:test", "--rerun", "--tests", TEST_CLASS],
                   environment, artifacts / "native-shell.log", require_success=False)
        report["tests"].append(assert_test_results(started, artifacts))
        if code:
            raise SmokeFailure(f"Native Gradle task failed ({code}); full output: {artifacts / 'native-shell.log'}")
        bus.check()
        if args.interactive:
            report["interactive"] = interactive_session(environment, requirements, artifacts, root)
        report["status"] = "passed"
        status = 0
    except BaseException as error:
        report["status"] = "failed"
        report["error"] = f"{type(error).__name__}: {error}"
        print(report["error"], file=sys.stderr, flush=True)
    finally:
        cleanup_errors = []
        if bus:
            try:
                bus.stop()
            except BaseException as error:
                cleanup_errors.append(str(error))
        if root:
            try:
                for directory in ("config", "data", "state"):
                    shutil.copytree(root / directory, artifacts / "private-profile" / directory, symlinks=True)
                shutil.copy2(root / "runtime/bus.conf", artifacts / "bus.conf")
            except BaseException as error:
                cleanup_errors.append(f"Retaining owned profile evidence: {error}")
            try:
                shutil.rmtree(root)
            except BaseException as error:
                cleanup_errors.append(f"Removing owned private directories: {error}")
        if cleanup_errors:
            report["cleanup_errors"] = cleanup_errors
            report["status"] = "failed"
            status = 1
        (artifacts / "results.json").write_text(json.dumps(report, ensure_ascii=True, indent=2) + "\n", encoding="utf-8")
        print(f"Input-method smoke evidence: {artifacts}", flush=True)
    return status


if __name__ == "__main__":
    def interrupted(signum, frame):
        raise KeyboardInterrupt(f"signal {signum}")

    signal.signal(signal.SIGINT, interrupted)
    signal.signal(signal.SIGTERM, interrupted)
    sys.exit(main())
