#!/usr/bin/env python3
"""Offline Flatpak acceptance, orchestrated by PortalSandboxNativeSmokeTest.

Parent runner contract:
  driver.py preflight --artifacts BUILD/sandbox [--installation SELECTOR]
  driver.py prepare --artifacts BUILD/sandbox [--installation SELECTOR]
  KONS_PORTAL_SANDBOX_PREPARED=BUILD/sandbox/prepared.json
  KONS_PORTAL_SANDBOX_SMOKE=1 KONS_PORTAL_NATIVE_SMOKE=1 <native JUnit runner>
  driver.py cleanup --prepared BUILD/sandbox/prepared.json  # also on JUnit failure

SELECTOR is user, system, name:ID, or path:/absolute/existing/installation;
KONS_PORTAL_FLATPAK_INSTALLATION supplies its default. Only info/create-usb read
that installation. All installs use a new private FLATPAK_USER_DIR and local
export repositories, with no dependency downloads, remotes or global changes.
prepare uses the manifest's actual build commands without flatpak-builder.

run emits JSONL action messages that MUST receive a native host response:
{id: ACTION_ID, ok: true, result: {...}}. The native test owns official services,
source windows and a live second-app decoy session. No manual consent timeout
is treated as a pass. host-build exposes both real C compilation commands for
hosts without Flatpak; it does not execute the client or claim sandbox proof.
"""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import queue
import re
import select
import shlex
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import threading
import time
import uuid

APP = "uk.yurin.kons.PortalSandboxSmoke"
DECOY = "uk.yurin.kons.PortalSandboxDecoy"
REFS = ["runtime/org.freedesktop.Sdk/x86_64/25.08", "runtime/org.freedesktop.Platform/x86_64/25.08"]
HERE = Path(__file__).resolve().parent
MANIFEST = HERE / (APP + ".json")


def emit(value):
    print(json.dumps(value, ensure_ascii=True, separators=(",", ":")), flush=True)


def save_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=True, indent=2) + "\n", encoding="utf-8")


def installation(selector):
    environment = os.environ.copy()
    if selector == "user":
        return ["--user"], environment
    if selector == "system":
        return ["--system"], environment
    if selector.startswith("name:") and re.fullmatch(r"[A-Za-z0-9_.-]+", selector[5:]):
        return ["--installation=" + selector[5:]], environment
    if selector.startswith("path:"):
        path = Path(selector[5:])
        if not path.is_absolute() or not (path / "repo").is_dir():
            raise ValueError("Existing Flatpak installation with repo/ required at " + str(path))
        environment["FLATPAK_USER_DIR"] = str(path.resolve())
        return ["--user"], environment
    raise ValueError("Installation selector must be user, system, name:ID or path:/absolute/existing/installation")


def preflight(selector, artifacts):
    result = {"event": "sandbox-prerequisites", "requested": True, "executed": False,
              "installation": selector, "required_refs": REFS, "missing": [], "refs": []}
    flatpak = shutil.which("flatpak")
    if not flatpak:
        result["missing"].append("executable: flatpak")
        result["refs"] = [{"ref": ref, "status": "unverified", "reason": "flatpak executable missing"} for ref in REFS]
    try:
        flags, environment = installation(selector)
    except ValueError as error:
        result["missing"].append(str(error))
        flags, environment = [], os.environ.copy()
    if flatpak and not result["missing"]:
        for ref in REFS:
            command = [flatpak, "info", *flags, "--show-commit", ref]
            try:
                check = subprocess.run(command, env=environment, text=True, stdout=subprocess.PIPE,
                                       stderr=subprocess.PIPE, timeout=30, check=False)
                commit = check.stdout.strip()
                if check.returncode or not re.fullmatch(r"[0-9a-f]{64}", commit):
                    result["missing"].append(ref + " in " + selector)
                    result["refs"].append({"ref": ref, "status": "missing", "diagnostic": check.stderr.strip(),
                                           "returncode": check.returncode})
                else:
                    result["refs"].append({"ref": ref, "status": "installed", "commit": commit})
            except subprocess.TimeoutExpired:
                result["missing"].append("responsive flatpak info for " + ref)
                result["refs"].append({"ref": ref, "status": "unverified", "reason": "flatpak info timed out"})
    result["ok"] = not result["missing"]
    save_json(artifacts / "prerequisites.json", result)
    emit(result)
    return result, flags, environment


def command(arguments, environment, log, timeout=900):
    with log.open("a", encoding="utf-8") as output:
        output.write("$ " + shlex.join(map(str, arguments)) + "\n")
        output.flush()
        process = subprocess.Popen(list(map(str, arguments)), env=environment, stdin=subprocess.DEVNULL,
                                   stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            code = process.wait(timeout=timeout)
        except BaseException:
            terminate(process)
            raise
        if code:
            raise RuntimeError("Command failed (" + str(code) + "); see " + str(log) + ": " + shlex.join(map(str, arguments)))


def terminate(process):
    if process.poll() is not None:
        return
    try:
        os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError:
        return
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=5)


def remove_work(prepared):
    work = Path(prepared["work"])
    if not work.exists():
        return
    marker = work / "owned-by-portal-sandbox"
    if (not work.is_absolute() or work.is_symlink() or not work.name.startswith("work-") or
            not marker.is_file() or marker.read_text(encoding="utf-8") != prepared["ownership_token"]):
        raise ValueError("Refusing cleanup of a directory not owned by this sandbox helper: " + str(work))
    shutil.rmtree(work)


def prepare(args):
    artifacts = args.artifacts.resolve()
    artifacts.mkdir(parents=True, exist_ok=True)
    target = artifacts / "prepared.json"
    if target.exists():
        previous = json.loads(target.read_text(encoding="utf-8"))
        if Path(previous["work"]).exists():
            raise ValueError("A private sandbox deployment is already prepared; run cleanup --prepared " + str(target))
    result, flags, source_environment = preflight(args.installation, artifacts)
    if not result["ok"]:
        return 2
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    if (manifest["app-id"] != APP or manifest["runtime-version"] != "25.08" or
            manifest["sdk"] != "org.freedesktop.Sdk" or manifest["runtime"] != "org.freedesktop.Platform" or
            manifest["finish-args"] != ["--socket=wayland", "--talk-name=org.freedesktop.portal.Desktop"]):
        raise ValueError("Sandbox manifest identity/runtime/least-privilege contract changed")
    work = Path(tempfile.mkdtemp(prefix="work-", dir=artifacts))
    work.chmod(0o700)
    token = uuid.uuid4().hex
    (work / "owned-by-portal-sandbox").write_text(token, encoding="utf-8")
    prepared = {"app_id": APP, "work": str(work), "ownership_token": token, "prepared": False,
                "source_installation": args.installation, "source_refs": result["refs"],
                "manifest_sha256": hashlib.sha256(MANIFEST.read_bytes()).hexdigest()}
    log = artifacts / "prepare.log"
    private = source_environment.copy()
    private.update(FLATPAK_USER_DIR=str(work / "installation"), FLATPAK_SYSTEM_DIR=str(work / "no-system"),
                   FLATPAK_SYSTEM_CACHE_DIR=str(work / "system-cache"))
    prepared["private_environment"] = {key: private[key] for key in
                                       ("FLATPAK_USER_DIR", "FLATPAK_SYSTEM_DIR", "FLATPAK_SYSTEM_CACHE_DIR")}
    # Preparation is local/offline work, never a reason to activate a helper on
    # the caller's desktop bus. run supplies the real private acceptance bus.
    unavailable_bus = "unix:path=" + str(work / "no-build-session-bus")
    private["DBUS_SESSION_BUS_ADDRESS"] = unavailable_bus
    source_environment["DBUS_SESSION_BUS_ADDRESS"] = unavailable_bus
    for key in ("DISPLAY", "WAYLAND_DISPLAY"):
        private.pop(key, None)
    try:
        export = work / "runtime-export"
        export.mkdir()
        # create-usb reads installed objects only. Neither source remotes nor any
        # installed ref is changed. Local install cannot fetch network dependencies.
        command(["flatpak", "create-usb", *flags, export, *REFS], source_environment, log)
        runtime_repo = export / ".ostree/repo"
        if not (runtime_repo / "config").is_file():
            raise RuntimeError("flatpak create-usb did not produce a local OSTree repository")
        command(["flatpak", "install", "--user", "--assumeyes", "--no-deps", "--no-related", "--no-gpg-verify",
                 runtime_repo, *REFS], private, log)
        build = work / "build"
        command(["flatpak", "build-init", "--arch=x86_64", build, APP,
                 "org.freedesktop.Sdk", "org.freedesktop.Platform", "25.08"], private, log)
        source = work / "source"
        source.mkdir()
        module = manifest["modules"][0]
        for item in module["sources"]:
            name = item["path"]
            if item["type"] != "file" or Path(name).name != name:
                raise ValueError("Only local sandbox fixture sources may be staged")
            shutil.copyfile(HERE / name, source / name)
        command(["flatpak", "build", "--die-with-parent", "--bind-mount=/run/build/portal-sandbox=" + str(source),
                 "--build-dir=/run/build/portal-sandbox", build, "/bin/sh", "-ec", "\n".join(module["build-commands"])], private, log)
        command(["flatpak", "build-finish", "--no-inherit-permissions", "--command=" + manifest["command"],
                 *manifest["finish-args"], build], private, log)
        shutil.copyfile(build / "metadata", artifacts / "installed-metadata.ini")
        app_repo = work / "app-repo"
        command(["flatpak", "build-export", "--arch=x86_64", app_repo, build, "smoke"], private, log)
        command(["flatpak", "install", "--user", "--assumeyes", "--no-deps", "--no-related", "--no-gpg-verify",
                 app_repo, "app/" + APP + "/x86_64/smoke"], private, log)
        prepared.update(prepared=True, consumer_binary=str(build / "files/bin/portal-restricted-consumer"))
        save_json(target, prepared)
        emit({"event": "sandbox-prepared", "ok": True, "prepared": str(target), "app_id": APP,
              "offline": True, "global_installation_modified": False})
        return 0
    except BaseException:
        remove_work(prepared)
        raise


class Actions:
    def __init__(self, artifacts):
        self.counter = 0
        self.log = (artifacts / "host-actions.jsonl").open("w", encoding="utf-8")

    def perform(self, action, **arguments):
        self.counter += 1
        request = {"event": "action", "id": "sandbox_action_" + str(self.counter),
                   "action": action, "arguments": arguments}
        emit(request)
        if not select.select([sys.stdin], [], [], 120)[0]:
            raise TimeoutError("Native host did not perform " + action)
        line = sys.stdin.readline()
        if not line:
            raise RuntimeError("Native host closed its action channel during " + action)
        reply = json.loads(line)
        self.log.write(json.dumps({"request": request, "reply": reply}, separators=(",", ":")) + "\n")
        self.log.flush()
        if reply.get("id") != request["id"] or reply.get("ok") is not True or not isinstance(reply.get("result"), dict):
            raise AssertionError("Native host action failed: " + repr(reply))
        return reply["result"]

    def close(self):
        self.log.close()


def run(args):
    artifacts = args.artifacts.resolve()
    artifacts.mkdir(parents=True, exist_ok=True)
    prepared = json.loads(args.prepared.read_text(encoding="utf-8"))
    if not prepared.get("prepared") or prepared.get("app_id") != APP:
        raise ValueError("A successful real sandbox prepare is required")
    work = Path(prepared["work"])
    marker = work / "owned-by-portal-sandbox"
    if not marker.is_file() or marker.read_text(encoding="utf-8") != prepared["ownership_token"]:
        raise ValueError("The prepared private Flatpak deployment no longer exists")
    environment = os.environ.copy()
    for name in ("DBUS_SESSION_BUS_ADDRESS", "WAYLAND_DISPLAY", "XDG_RUNTIME_DIR", "PIPEWIRE_RUNTIME_DIR"):
        if not environment.get(name):
            raise ValueError("Isolated native runner must supply " + name)
    if environment.get("KONS_PORTAL_NATIVE_SMOKE") != "1":
        raise ValueError("Only the explicit isolated native runner may execute sandbox acceptance")
    selected, unselected = args.selected_file.resolve(), args.unselected_file.resolve()
    if selected == unselected or not selected.is_file() or not unselected.is_file():
        raise ValueError("Two distinct actual host files are required for the isolation assertion")
    selected_sha = hashlib.sha256(selected.read_bytes()).hexdigest()
    ordinary_socket = str(Path(environment["PIPEWIRE_RUNTIME_DIR"]) / environment.get("PIPEWIRE_REMOTE", "pipewire-0"))
    if not Path(ordinary_socket).is_socket():
        raise ValueError("The private PipeWire daemon's actual ordinary socket must exist on the host: " + ordinary_socket)
    environment.update(prepared["private_environment"])
    home = work / "client-home"
    home.mkdir()
    environment["HOME"] = str(home)
    for key, leaf in (("XDG_CONFIG_HOME", "config"), ("XDG_DATA_HOME", "data"),
                      ("XDG_CACHE_HOME", "cache"), ("XDG_STATE_HOME", "state")):
        directory = home / leaf
        directory.mkdir()
        environment[key] = str(directory)
    actions = Actions(artifacts)
    process = None
    events = []
    reader = None
    transcript = None
    stderr = None
    facts = queue.Queue()
    try:
        decoy = actions.perform("start-decoy", consumer_binary=prepared["consumer_binary"])
        if (decoy.get("app_id") != DECOY or decoy.get("active") is not True or
                not isinstance(decoy.get("node_id"), int) or not 0 <= decoy["node_id"] < 2**32 - 1 or
                not isinstance(decoy.get("serial"), int) or not 0 < decoy["serial"] < 2**64):
            raise AssertionError("Native host did not establish a distinct live second-app capture: " + repr(decoy))
        save_json(artifacts / "decoy.json", decoy)
        argv = ["flatpak", "run", "--user", "--arch=x86_64", "--branch=smoke", "--die-with-parent", "--no-a11y-bus",
                "--unset-env=PIPEWIRE_RUNTIME_DIR", "--unset-env=PIPEWIRE_REMOTE", "--unset-env=PULSE_SERVER",
                "--env=GIO_USE_VFS=local", APP,
                "--selected-file=" + str(selected), "--unselected-file=" + str(unselected),
                "--selected-sha256=" + selected_sha, "--ordinary-socket=" + ordinary_socket,
                "--forbidden-node=" + str(decoy["node_id"]), "--forbidden-serial=" + str(decoy["serial"])]
        save_json(artifacts / "invocation.json", {"argv": argv, "selected_sha256": selected_sha,
                  "source_refs": prepared["source_refs"], "filesystem_grants": [], "ordinary_pipewire_socket_grant": False})
        transcript = (artifacts / "sandbox-client.jsonl").open("w", encoding="utf-8")
        stderr = (artifacts / "sandbox-client.stderr").open("w", encoding="utf-8")
        process = subprocess.Popen(argv, env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                   stderr=stderr, text=True, encoding="utf-8", errors="strict", start_new_session=True)

        def observe():
            try:
                for line in process.stdout:
                    transcript.write(line)
                    transcript.flush()
                    value = json.loads(line)
                    if not isinstance(value, dict) or not isinstance(value.get("event"), str):
                        raise ValueError("Sandbox client emitted invalid JSONL")
                    facts.put(value)
            except BaseException as error:
                facts.put(error)
            finally:
                process.stdout.close()
                facts.put(None)

        reader = threading.Thread(target=observe, name="portal-flatpak-output", daemon=True)
        reader.start()
        completed = False
        while True:
            try:
                fact = facts.get(timeout=120)
            except queue.Empty as error:
                raise TimeoutError("Sandbox client stalled; inspect " + str(artifacts / "sandbox-client.jsonl")) from error
            if fact is None:
                break
            if isinstance(fact, BaseException):
                raise fact
            event = fact["event"]
            if event == "error":
                raise AssertionError("Sandbox acceptance failed: " + json.dumps(fact))
            if event == "request":
                action = {"OpenFile": "select-file", "Screenshot": "approve-screenshot", "Start": "select-stream"}.get(fact["method"])
                if action:
                    reply = actions.perform(action, request_path=fact["handle"], app_id=APP,
                                            selected_file=str(selected) if action == "select-file" else None)
                    if reply.get("app_id") != APP or reply.get("input") != "native-pointer":
                        raise AssertionError("Consent was not real native input for the frontend-observed sandbox identity")
            if event == "artifact":
                name = fact["name"]
                if name not in {"sandbox-screenshot.png", "sandbox-frame-first.ppm", "sandbox-frame-last.ppm"}:
                    raise ValueError("Unexpected sandbox artifact name")
                content = base64.b64decode(fact["base64"], validate=True)
                if len(content) != fact["bytes"] or hashlib.sha256(content).hexdigest() != fact["sha256"]:
                    raise AssertionError("Exported sandbox artifact bytes/digest do not match")
                if name.endswith(".png"):
                    if not content.startswith(b"\x89PNG\r\n\x1a\n") or len(content) < 24:
                        raise AssertionError("Screenshot is not an actual PNG")
                    width, height = struct.unpack(">II", content[16:24])
                    if not width or not height:
                        raise AssertionError("Screenshot has empty dimensions")
                elif not content.startswith(b"P6\n"):
                    raise AssertionError("Consumer artifact is not a real PPM")
                with (artifacts / name).open("xb") as output:
                    output.write(content)
                fact = {key: value for key, value in fact.items() if key != "base64"}
                fact["file"] = str(artifacts / name)
            if event == "sandbox-complete":
                completed = fact.get("ok") is True and fact.get("host_registry_used") is False
            events.append(fact)
            emit({"event": "sandbox-fact", "fact": fact})
        code = process.wait(timeout=10)
        if code or not completed:
            raise AssertionError("Real Flatpak client failed or did not complete (exit " + str(code) + ")")
        required = {"flatpak-identity", "selected-document", "documents-readable", "approved-stream", "frontend-remote",
                    "registry-audit", "consumer-summary", "ordinary-socket-denied", "host-file-denied"}
        observed = {value["event"] for value in events}
        if required - observed:
            raise AssertionError("Missing sandbox evidence: " + repr(sorted(required - observed)))
        for event in ("registry-audit", "consumer-summary"):
            if not any(value["event"] == event and value.get("ok") is True for value in events):
                raise AssertionError("Missing successful actual " + event)
        for name in ("sandbox-screenshot.png", "sandbox-frame-first.ppm", "sandbox-frame-last.ppm"):
            if not (artifacts / name).is_file():
                raise AssertionError("Missing actual sandbox output " + name)
        alive = actions.perform("assert-decoy-alive", node_id=decoy["node_id"], serial=decoy["serial"])
        if alive.get("active") is not True:
            raise AssertionError("The unapproved node disappeared before the restriction assertion")
        result = {"event": "sandbox-result", "requested": True, "executed": True, "ok": True, "app_id": APP,
                  "host_registry_used": False, "decoy_alive_throughout": True, "decoy": decoy, "facts": events}
        save_json(artifacts / "result.json", result)
        emit(result)
        return 0
    except BaseException as error:
        save_json(artifacts / "result.json", {"event": "sandbox-result", "requested": True, "executed": process is not None,
                  "ok": False, "error": str(error), "facts": events})
        raise
    finally:
        if process:
            terminate(process)
        if reader:
            reader.join(timeout=10)
            if reader.is_alive():
                raise RuntimeError("Owned sandbox stdout observer did not terminate")
        if transcript:
            transcript.close()
        if stderr:
            stderr.close()
        actions.close()
        remove_work(prepared)
        emit({"event": "sandbox-cleanup", "ok": True})


def host_build(args):
    args.artifacts.mkdir(parents=True, exist_ok=True)
    log = args.artifacts / "host-build.log"
    for source, binary, packages in (("sandbox-client.c", "portal-sandbox-client", ["gio-unix-2.0"]),
                                     ("restricted-consumer.c", "portal-restricted-consumer", ["gio-2.0", "libpipewire-0.3"])):
        flags = subprocess.run(["pkg-config", "--cflags", "--libs", *packages], check=True,
                               stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True).stdout
        command([os.environ.get("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror", HERE / source,
                 *shlex.split(flags), "-o", args.artifacts / binary], os.environ.copy(), log, timeout=60)
    emit({"event": "sandbox-host-build", "ok": True, "runtime_executed": False, "sandbox_proven": False})
    return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    subs = parser.add_subparsers(dest="operation", required=True)
    for name in ("preflight", "prepare"):
        sub = subs.add_parser(name)
        sub.add_argument("--installation", default=os.environ.get("KONS_PORTAL_FLATPAK_INSTALLATION", "user"))
        sub.add_argument("--artifacts", type=Path, required=True)
    sub = subs.add_parser("run")
    sub.add_argument("--prepared", type=Path, required=True)
    sub.add_argument("--artifacts", type=Path, required=True)
    sub.add_argument("--selected-file", type=Path, required=True)
    sub.add_argument("--unselected-file", type=Path, required=True)
    sub = subs.add_parser("cleanup")
    sub.add_argument("--prepared", type=Path, required=True)
    sub = subs.add_parser("host-build")
    sub.add_argument("--artifacts", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.operation == "preflight":
            return 0 if preflight(args.installation, args.artifacts.resolve())[0]["ok"] else 2
        if args.operation == "prepare":
            return prepare(args)
        if args.operation == "run":
            return run(args)
        if args.operation == "host-build":
            return host_build(args)
        if args.prepared.exists():
            remove_work(json.loads(args.prepared.read_text(encoding="utf-8")))
        emit({"event": "sandbox-cleanup", "ok": True})
        return 0
    except Exception as error:
        emit({"event": "error", "component": "sandbox-driver", "operation": args.operation,
              "message": str(error), "ok": False})
        return 2


if __name__ == "__main__":
    sys.exit(main())
