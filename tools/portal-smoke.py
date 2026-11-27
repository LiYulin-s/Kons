#!/usr/bin/env python3
"""Owned private-bus/PipeWire native portal acceptance; never touches the host session manager."""
import argparse
import datetime
import functools
import http.server
import json
import os
from pathlib import Path
import re
import shutil
import signal
import socketserver
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

REPO = Path(__file__).resolve().parent.parent
FIXTURES = REPO / "kons-shell/test/fixtures/portal"
NATIVE_CLASSES = [
    "PortalNotificationNativeSmokeTest", "PortalWallpaperNativeSmokeTest",
    "PortalNativeSmokeTest", "PortalChooserNativeSmokeTest", "PortalCaptureNativeSmokeTest",
    "PortalGlobalShortcutsNativeSmokeTest", "PortalScreenshotNativeSmokeTest",
    "PortalScreenCastNativeSmokeTest", "PortalToolkitNativeSmokeTest", "PortalActivationNativeSmokeTest",
]


class SmokeFailure(RuntimeError):
    pass


class Child:
    def __init__(self, command, environment, log, cwd=REPO):
        self.command = [str(value) for value in command]
        self.log = Path(log)
        self.output = self.log.open("wb")
        try:
            self.process = subprocess.Popen(self.command, cwd=cwd, env=environment, stdin=subprocess.DEVNULL,
                                            stdout=self.output, stderr=subprocess.STDOUT, start_new_session=True)
        except BaseException:
            self.output.close()
            raise

    def check(self):
        code = self.process.poll()
        if code is not None:
            raise SmokeFailure(f"Owned process exited ({code}): {self.command}; log={self.log}")

    def stop(self):
        if self.process.poll() is None:
            os.killpg(self.process.pid, signal.SIGTERM)
            try:
                self.process.wait(timeout=30)
            except subprocess.TimeoutExpired:
                os.killpg(self.process.pid, signal.SIGKILL)
                self.process.wait(timeout=10)
        self.output.close()


def capture(command, environment, timeout=30):
    result = subprocess.run([str(value) for value in command], cwd=REPO, env=environment,
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    if result.returncode:
        raise SmokeFailure(f"Command failed ({result.returncode}): {command}\n{result.stderr}\n{result.stdout}")
    return result.stdout


def run(command, environment, log):
    print("Running:", " ".join(str(value) for value in command), flush=True)
    child = Child(command, environment, log)
    try:
        code = child.process.wait()
        if code:
            raise SmokeFailure(f"Command failed ({code}); full output: {child.log}")
    finally:
        child.stop()


def wait_until(description, probe, children=(), timeout=30):
    deadline = time.monotonic() + timeout
    while True:
        for child in children:
            child.check()
        try:
            result = probe()
            if result:
                return result
        except (OSError, subprocess.TimeoutExpired, SmokeFailure, json.JSONDecodeError):
            pass
        if time.monotonic() >= deadline:
            raise SmokeFailure(f"Timed out waiting for {description}")
        time.sleep(0.05)


class PrivateMedia:
    def __init__(self, environment, artifacts):
        self.environment = environment
        self.artifacts = artifacts
        self.pipewire = None
        self.wireplumber = None
        self.generation = 0
        self.lock = threading.Lock()

    def status(self):
        def pid(child):
            return child.process.pid if child and child.process.poll() is None else None
        return {"ok": True, "pipewire_pid": pid(self.pipewire), "wireplumber_pid": pid(self.wireplumber)}

    def start(self):
        with self.lock:
            self._stop()
            self.generation += 1
            self.pipewire = Child(["pipewire"], self.environment, self.artifacts / f"pipewire-{self.generation}.log")
            try:
                wait_until("private PipeWire core", lambda: capture(["pw-cli", "info", "0"], self.environment, 2), [self.pipewire])
                self.wireplumber = Child(["wireplumber", "--profile=policy"], self.environment,
                                        self.artifacts / f"wireplumber-{self.generation}.log")

                last_dump = []
                def policy_connected():
                    nonlocal last_dump
                    last_dump = json.loads(capture(["pw-dump"], self.environment, 2))
                    for value in last_dump:
                        props = value.get("info", {}).get("props", {})
                        pid = props.get("pipewire.sec.pid", props.get("application.process.id"))
                        if value.get("type") == "PipeWire:Interface:Client" and str(pid) == str(self.wireplumber.process.pid):
                            return True
                    return False
                try:
                    wait_until("private WirePlumber policy client", policy_connected, [self.pipewire, self.wireplumber])
                finally:
                    (self.artifacts / f"pipewire-registry-{self.generation}.json").write_text(json.dumps(last_dump, indent=2) + "\n")
                return self.status()
            except BaseException:
                self._stop()
                raise

    def _stop(self):
        errors = []
        for child in (self.wireplumber, self.pipewire):
            if child:
                try:
                    child.stop()
                except BaseException as error:
                    errors.append(error)
        self.wireplumber = None
        self.pipewire = None
        if errors:
            raise errors[0]

    def stop(self):
        with self.lock:
            self._stop()
            return self.status()


class MediaControl(socketserver.UnixStreamServer):
    allow_reuse_address = False

    def __init__(self, address, media):
        self.media = media
        super().__init__(address, MediaCommand)
        os.chmod(address, 0o600)


class MediaCommand(socketserver.StreamRequestHandler):
    def handle(self):
        self.request.settimeout(40)
        try:
            request = json.loads(self.rfile.readline(4097))
            operation = request.get("op")
            if operation == "start":
                response = self.server.media.start()
            elif operation == "stop":
                response = self.server.media.stop()
            elif operation == "status":
                response = self.server.media.status()
            else:
                raise ValueError("Only start, stop and status are supported")
        except Exception as error:
            response = {"ok": False, "error": str(error)}
        self.wfile.write((json.dumps(response) + "\n").encode("utf-8"))
        self.wfile.flush()


def assert_test_results(module, classes, started):
    evidence = []
    for name in classes:
        path = REPO / module / "build/test-results/test" / f"TEST-{name}.xml"
        if not path.is_file() or path.stat().st_mtime < started - 1:
            raise SmokeFailure(f"Missing fresh test result: {path}")
        root = ET.parse(path).getroot()
        counts = {key: int(root.attrib.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
        if counts["tests"] == 0 or any(counts[key] for key in ("failures", "errors", "skipped")):
            raise SmokeFailure(f"Explicit native run must not fail or skip: {name}: {counts}")
        evidence.append({"class": name, **counts, "result": str(path)})
    return evidence


def prerequisites(environment, interactive):
    commands = ["dbus-daemon", "dbus-send", "pipewire", "wireplumber", "pw-cli", "pw-dump",
                "python3", "cc", "meson", "ninja", "pkg-config", "wayland-scanner", "update-desktop-database", "chromium"]
    missing = [command for command in commands if shutil.which(command, path=environment.get("PATH")) is None]
    for executable in ("/usr/lib/xdg-desktop-portal", "/usr/lib/xdg-document-portal", "/usr/lib/xdg-permission-store"):
        if not os.access(executable, os.X_OK):
            missing.append(executable)
    if missing:
        raise SmokeFailure("Missing native portal prerequisites: " + ", ".join(missing))
    capture(["pkg-config", "--exists", "libpipewire-0.3", "libspa-0.2", "wayland-client", "wayland-server", "libdrm", "pixman-1", "egl", "glesv2", "gbm", "libinput", "libseat", "libdisplay-info", "hwdata"], environment)
    capture(["/usr/bin/python", "-c", "import dbus,gi; gi.require_version('Gtk','3.0'); from gi.repository import Gtk,Gio"], environment)
    if not Path(environment.get("JAVA_HOME", ""), "bin/java").is_file():
        raise SmokeFailure("Select JDK 27 with JAVA_HOME (for example /usr/lib/jvm/java-27-openjdk)")
    version = capture([Path(environment["JAVA_HOME"]) / "bin/java", "--version"], environment).splitlines()[0]
    if not version.split()[1].split(".")[0].split("-")[0] == "27":
        raise SmokeFailure(f"JDK 27 is required, selected: {version}")


def isolated_environment(root, prefix, backend, outputs, original):
    environment = original.copy()
    for key in ("WLR_BACKENDS", "KONS_SLOT_NATIVE_SMOKE", "KONS_SIZING_CLIENT", "KONS_PORTAL_NATIVE_SMOKE",
                "KONS_PIPEWIRE_NATIVE_TEST", "KONS_SPA_POD_FIXTURE", "KONS_PORTAL_SANDBOX_SMOKE",
                "KONS_SESSION_READY_FILE", "DISPLAY", "DBUS_SESSION_BUS_ADDRESS", "XDG_DESKTOP_PORTAL_DIR"):
        environment.pop(key, None)
    for key, subdirectory in (("HOME", "home"), ("XDG_CONFIG_HOME", "config"), ("XDG_DATA_HOME", "data"),
                              ("XDG_CACHE_HOME", "cache"), ("XDG_STATE_HOME", "state"), ("XDG_PICTURES_DIR", "pictures"),
                              ("PIPEWIRE_RUNTIME_DIR", "pipewire")):
        path = root / subdirectory
        path.mkdir(mode=0o700)
        environment[key] = str(path)
    runtime = root / "runtime"
    runtime.mkdir(mode=0o700)
    if backend == "headless":
        environment["XDG_RUNTIME_DIR"] = str(runtime)
        environment.pop("WAYLAND_DISPLAY", None)
        environment["WLR_HEADLESS_OUTPUTS"] = str(outputs)
    else:
        if not original.get("XDG_RUNTIME_DIR") or not original.get("WAYLAND_DISPLAY"):
            raise SmokeFailure("Nested Wayland requires the original XDG_RUNTIME_DIR and WAYLAND_DISPLAY")
        environment["XDG_RUNTIME_DIR"] = original["XDG_RUNTIME_DIR"]
        environment["WAYLAND_DISPLAY"] = original["WAYLAND_DISPLAY"]
        environment["WLR_WL_OUTPUTS"] = str(outputs)
    environment.update(WLR_BACKENDS=backend, WLR_RENDERER="gles2", XDG_CURRENT_DESKTOP="Kons",
                       XDG_DATA_DIRS=f"{prefix}/share:/usr/local/share:/usr/share", PIPEWIRE_REMOTE="pipewire-0",
                       KONS_PORTAL_PREFIX=str(prefix), KONS_PORTAL_NATIVE_SMOKE="1",
                       KONS_PIPEWIRE_NATIVE_TEST="1", KONS_SPA_POD_FIXTURE="1")
    return environment


def bus_configuration(root, prefix, environment):
    services = root / "official-services"
    services.mkdir(mode=0o700)
    for name in ("org.freedesktop.portal.Desktop", "org.freedesktop.portal.Documents", "org.freedesktop.impl.portal.PermissionStore"):
        source = Path("/usr/share/dbus-1/services") / f"{name}.service"
        # These private copies use Exec, never the host systemd user manager.
        lines = [line for line in source.read_text().splitlines() if not line.startswith("SystemdService=")]
        (services / source.name).write_text("\n".join(lines) + "\n")
    fixture_services = Path(environment["XDG_DATA_HOME"]) / "dbus-1/services"
    fixture_services.mkdir(parents=True, mode=0o700)
    address = f"unix:path={root}/runtime/bus"
    environment["DBUS_SESSION_BUS_ADDRESS"] = address
    directories = [prefix / "share/dbus-1/services", services, fixture_services]
    text = "<busconfig><type>session</type><listen>" + escape(address) + "</listen><auth>EXTERNAL</auth>"
    text += "".join("<servicedir>" + escape(str(path)) + "</servicedir>" for path in directories)
    text += '<policy context="default"><allow user="*"/><allow own="*"/><allow send_destination="*"/><allow receive_sender="*"/></policy></busconfig>\n'
    config = root / "runtime/bus.conf"
    config.write_text(text)
    return config


def interactive_session(prefix, environment, artifacts, root):
    session = Child([prefix / "bin/kons-shell", "--session"], environment, artifacts / "session.log")
    browser = None
    httpd = None
    server_thread = None
    try:
        def display_ready():
            text = session.log.read_text(errors="replace")
            match = re.search(r"^KONS_SESSION_READY=([A-Za-z0-9_.-]+)$", text, re.MULTILINE)
            return match.group(1) if match else None
        display = wait_until("installed session and frontend readiness", display_ready, [session])
        client_environment = environment.copy()
        client_environment["WAYLAND_DISPLAY"] = display
        client_environment.pop("DISPLAY", None)
        handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(FIXTURES))
        httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
        server_thread = threading.Thread(target=httpd.serve_forever, name="portal-browser-fixture", daemon=True)
        server_thread.start()
        url = f"http://127.0.0.1:{httpd.server_port}/browser.html"
        browser = Child(["chromium", "--ozone-platform=wayland", f"--user-data-dir={root / 'chromium'}",
                         "--no-first-run", url], client_environment, artifacts / "chromium.log")
        print(f"Private Kons display: {display}; browser fixture: {url}", flush=True)
        print("Use Share and the real Kons chooser; close the Kons window to end the owned session.", flush=True)
        code = session.process.wait()
        if code:
            raise SmokeFailure(f"Installed session failed ({code}); log={session.log}")
    finally:
        if browser:
            browser.stop()
        session.stop()
        if httpd:
            httpd.shutdown()
            httpd.server_close()
        if server_thread:
            server_thread.join(timeout=10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--backend", choices=("headless", "wayland"), default="headless")
    parser.add_argument("--outputs", type=int, default=2)
    parser.add_argument("--prefix", type=Path, default=REPO / "build/portal-install")
    parser.add_argument("--interactive", action="store_true")
    parser.add_argument("--sandbox", action="store_true")
    args = parser.parse_args()
    if args.outputs < 1 or not args.prefix.is_absolute():
        parser.error("--outputs must be positive and --prefix must be absolute")
    if args.interactive and args.backend != "wayland":
        parser.error("--interactive requires --backend=wayland so native consent is visible")
    prefix = args.prefix.resolve()
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    artifacts = REPO / "build/native-smoke/portals" / f"runner-{stamp}-{os.getpid()}"
    artifacts.mkdir(parents=True)
    (artifacts.parent / "runner-latest.txt").write_text(str(artifacts) + "\n")
    original = os.environ.copy()
    original.setdefault("JAVA_HOME", "/usr/lib/jvm/java-27-openjdk")
    report = {"backend": args.backend, "outputs": args.outputs, "prefix": str(prefix), "status": "running",
              "sandbox": {"executed": False, "reason": "not requested"}, "tests": []}
    root = Path(tempfile.mkdtemp(prefix="kons-portal-smoke-"))
    owned = []
    media = None
    control = None
    control_thread = None
    prepared = None
    status = 1
    try:
        prerequisites(original, args.interactive)
        build_environment = original.copy()
        for key in ("WLR_BACKENDS", "KONS_SLOT_NATIVE_SMOKE", "KONS_SIZING_CLIENT", "KONS_PORTAL_NATIVE_SMOKE",
                    "KONS_PIPEWIRE_NATIVE_TEST", "KONS_SPA_POD_FIXTURE", "KONS_PORTAL_SANDBOX_SMOKE"):
            build_environment.pop(key, None)
        run([REPO / "gradlew", ":kons-shell:installPortal", f"-PportalPrefix={prefix}"], build_environment, artifacts / "install.log")
        environment = isolated_environment(root, prefix, args.backend, args.outputs, original)
        if args.sandbox:
            sandbox_artifacts = artifacts / "sandbox"
            sandbox_artifacts.mkdir()
            driver = FIXTURES / "sandbox/driver.py"
            run([sys.executable, driver, "preflight", "--artifacts", sandbox_artifacts], original, artifacts / "sandbox-preflight.log")
            run([sys.executable, driver, "prepare", "--artifacts", sandbox_artifacts], original, artifacts / "sandbox-prepare.log")
            prepared = sandbox_artifacts / "prepared.json"
            environment["KONS_PORTAL_SANDBOX_PREPARED"] = str(prepared)
            environment["KONS_PORTAL_SANDBOX_SMOKE"] = "1"
            report["sandbox"] = {"executed": False, "reason": "prepared", "prepared": str(prepared)}
        else:
            report["sandbox"]["reason"] = "not requested; host Registry coverage is not sandbox proof"
        config = bus_configuration(root, prefix, environment)
        daemon = Child(["dbus-daemon", f"--config-file={config}", "--nofork", "--nopidfile"], environment, artifacts / "bus.log")
        owned.append(daemon)
        wait_until("private session bus", lambda: capture(["dbus-send", "--session", "--print-reply", "--dest=org.freedesktop.DBus",
                   "/org/freedesktop/DBus", "org.freedesktop.DBus.GetId"], environment, 2), [daemon])
        media = PrivateMedia(environment, artifacts)
        report["media"] = media.start()
        control_path = root / "runtime/media-control.sock"
        control = MediaControl(str(control_path), media)
        control_thread = threading.Thread(target=control.serve_forever, name="private-media-control", daemon=True)
        control_thread.start()
        environment["KONS_PIPEWIRE_CONTROL_SOCKET"] = str(control_path)
        if args.interactive:
            if args.sandbox:
                raise SmokeFailure("Use automated --sandbox for the complete sandbox checks; interactive mode is manual desktop inspection")
            print("Starting private installed Kons session. Only its processes will be stopped on exit.", flush=True)
            print(f"Artifacts: {artifacts}", flush=True)
            interactive_session(prefix, environment, artifacts, root)
            report["status"] = "interactive-session-ended"
            report["manual_acceptance"] = "not inferred from process exit; inspect the session and client evidence"
        else:
            base_classes = ["uk.yurin.kons.pipewire.SpaPodCodecTest", "uk.yurin.kons.pipewire.PipeWireProducerTest"]
            started = time.time()
            command = [REPO / "gradlew", ":kons-base:test", "--rerun"]
            for name in base_classes:
                command += ["--tests", name]
            run(command, environment, artifacts / "native-base.log")
            report["tests"] += assert_test_results("kons-base", base_classes, started)
            shell_classes = ["uk.yurin.kons.shell." + name for name in NATIVE_CLASSES]
            if args.sandbox:
                shell_classes.append("uk.yurin.kons.shell.PortalSandboxNativeSmokeTest")
            started = time.time()
            command = [REPO / "gradlew", ":kons-shell:test", "--rerun"]
            for name in shell_classes:
                command += ["--tests", name]
            run(command, environment, artifacts / "native-shell.log")
            report["tests"] += assert_test_results("kons-shell", shell_classes, started)
            if args.sandbox:
                report["sandbox"] = {"executed": True, "prepared": str(prepared)}
            report["status"] = "passed"
        status = 0
    except BaseException as error:
        report["status"] = "failed"
        report["error"] = f"{type(error).__name__}: {error}"
        print(report["error"], file=sys.stderr, flush=True)
    finally:
        cleanup_errors = []
        if control:
            try:
                if control_thread and control_thread.is_alive():
                    control.shutdown()
                control.server_close()
            except BaseException as error:
                cleanup_errors.append(str(error))
        if control_thread:
            control_thread.join(timeout=10)
        if media:
            try:
                media.stop()
            except BaseException as error:
                cleanup_errors.append(str(error))
        for child in reversed(owned):
            try:
                child.stop()
            except BaseException as error:
                cleanup_errors.append(str(error))
        if prepared:
            try:
                capture([sys.executable, FIXTURES / "sandbox/driver.py", "cleanup", "--prepared", prepared], original)
            except BaseException as error:
                cleanup_errors.append(str(error))
        try:
            if (root / "runtime").is_dir():
                saved = artifacts / "runtime-config"
                saved.mkdir()
                for entry in (root / "runtime").iterdir():
                    if entry.is_file():
                        shutil.copy2(entry, saved / entry.name)
            shutil.rmtree(root)
        except BaseException as error:
            cleanup_errors.append(str(error))
        if cleanup_errors:
            report["cleanup_errors"] = cleanup_errors
            report["status"] = "failed"
            status = 1
        (artifacts / "results.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        print(f"Portal smoke evidence: {artifacts}", flush=True)
    return status


if __name__ == "__main__":
    def interrupted(signum, frame):
        raise KeyboardInterrupt(f"signal {signum}")
    signal.signal(signal.SIGINT, interrupted)
    signal.signal(signal.SIGTERM, interrupted)
    sys.exit(main())
