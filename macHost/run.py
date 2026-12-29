#!/usr/bin/env python3
"""Measure the fixed XPC test worker. Live modes erase the contents of its Data directory."""
import argparse
import errno
import fcntl
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parent
LS = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
SANDBOX = "com.apple.security.app-sandbox"
BUILD = ROOT / "build"
PARENT = "app.renkan.test.machost"
WORKER = PARENT + ".worker"
CONTAINER = Path.home() / "Library/Containers" / WORKER
EXCEPTIONS = ["allow-jit", "allow-unsigned-executable-memory", "disable-library-validation"]
CS_RUNTIME = 0x10000


def enforcement(event):
    return {
        "Parent reads home canary in place": event["parent"] == 0 and event["read"],
        "Live service sandbox": event["sandbox"] == 1,
        "Service denied same home canary": event["error"] in (errno.EPERM, errno.EACCES),
        "Live service hardened runtime": bool(event["flags"] & CS_RUNTIME),
    }


def bundle(path, name, identifier, parent, jdk, mode):
    contents = path / "Contents"
    binary = contents / "MacOS" / name
    binary.parent.mkdir(parents=True)
    info = dict(CFBundleExecutable=name, CFBundleIdentifier=identifier, CFBundleVersion="1",
                CFBundlePackageType="APPL" if name == "parent" else "XPC!")
    if name == "service":
        info["XPCService"] = dict(ServiceType="Application", RunLoopType="dispatch_main")
    (contents / "Info.plist").write_bytes(plistlib.dumps(info))
    extra = [ROOT / "item.m"]
    if jdk:
        extra.append("-DWITH_JVM")
    framework = "AppKit"
    if name == "service":
        if mode in ("boards", "headless"):
            extra += ["-DCANDIDATES", "-framework", "ApplicationServices", ROOT / "candidates.m"]
            if mode == "headless":
                framework = "Foundation"
                extra.append("-DHEADLESS")
        else:
            extra.append(ROOT / "controls.m")
    if jdk and name == "service":
        extra += ["-I", jdk / "include", "-I", jdk / "include/darwin", ROOT / "jvm.m"]
    subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Wall", "-Wextra", "-Werror",
                    "-Wno-unused-parameter", "-framework", framework, "-framework", "CoreServices", "-framework", "Security", "-mmacosx-version-min=14",
                    f'-DPARENT_ID="{parent}"', *extra, ROOT / f"{name}.m", "-o", binary], check=True)
    return binary


def sign(path, entitlements, work):
    plist = work / "entitlements.plist"
    plist.write_bytes(plistlib.dumps(entitlements))
    subprocess.run(["codesign", "--force", "-s", "-", "--options", "runtime",
                    "--entitlements", plist, path], check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    subprocess.run(["codesign", "--verify", "--strict", path], check=True)
    actual = subprocess.check_output(["codesign", "-d", "--entitlements", ":-", path], stderr=subprocess.PIPE)
    if (plistlib.loads(actual) if actual else {}) != entitlements:
        raise RuntimeError("Unexpected signed entitlements")
    detail = subprocess.check_output(["codesign", "-dvvv", path], stderr=subprocess.STDOUT, text=True)
    if not re.search(r"flags=0x[0-9a-f]+\(.*runtime.*\)", detail) or "Signature=adhoc" not in detail:
        raise RuntimeError("Expected hardened ad-hoc signature")
    digest = re.search(r"^CDHash=([a-f0-9]+)$", detail, re.M)[1]
    print(path.relative_to(work) if path.is_file() else path.name, digest, entitlements, flush=True)
    return digest


def is_jdk21(version):
    return version == "21" or version.startswith("21.")


def package_runtime(work, service, jdk):
    resources = service / "Contents/Resources"
    resources.mkdir()
    runtime = resources / "runtime"
    version = subprocess.check_output([jdk / "bin/jlink", "--version"], text=True).strip()
    if not is_jdk21(version):
        raise ValueError("Expected a JDK 21 home")
    print("jlink", version)
    subprocess.run([jdk / "bin/jlink", "--add-modules", "java.base", "--strip-debug",
                    "--no-header-files", "--no-man-pages", "--strip-native-commands",
                    "--output", runtime], check=True)
    subprocess.run([jdk / "bin/javac", "-d", resources, ROOT / "Probe.java"], check=True)
    if 'MODULES="java.base"' not in (runtime / "release").read_text().splitlines():
        raise RuntimeError("Unexpected runtime modules")
    files = []
    for path in runtime.rglob("*"):
        if path.is_symlink():
            path.resolve(strict=True).relative_to(runtime)
        elif path.is_file():
            files.append(path)
    kinds = subprocess.check_output(["file", "-b", *files], text=True).splitlines()
    if len(kinds) != len(files):
        raise RuntimeError("Incomplete Mach-O inventory")
    binaries = [file for file, kind in zip(files, kinds) if "Mach-O" in kind]
    if runtime / "lib/server/libjvm.dylib" not in binaries:
        raise RuntimeError("Missing JVM library")
    for binary in sorted(binaries):
        sign(binary, {}, work)
    print("Signed runtime binaries", len(binaries))


def absent(path):
    try:
        path.lstat()
    except FileNotFoundError:
        return True
    return False


def running(binary):
    output = subprocess.check_output(["ps", "-ww", "-axo", "pid=,comm="], text=True)
    for line in output.splitlines():
        fields = line.split(None, 1)
        if len(fields) == 2 and fields[1] == str(binary):
            yield int(fields[0])


def wipe():
    data = CONTAINER / "Data"
    if CONTAINER.is_symlink() or data.is_symlink():
        raise RuntimeError("Refusing redirected container")
    if absent(data):
        return
    if not shutil.rmtree.avoids_symlink_attacks:
        raise RuntimeError("Need fd-based directory deletion")
    for item in data.iterdir():
        if item.is_symlink() or not item.is_dir():
            item.unlink()
        else:
            shutil.rmtree(item)
    if any(data.iterdir()):
        raise RuntimeError("Incomplete Data cleanup")


def minimum(matrix):
    for mask in sorted(matrix, key=lambda m: (bin(m).count("1"), m)):
        if matrix[mask] is True and all(
                matrix.get(m) is False for m in range(8)
                if bin(m).count("1") < bin(mask).count("1")):
            return mask
    return None


def descendants(children, survivors):
    return not survivors.intersection(children) if children else None


def seal(work, app, service, mask):
    entitlements = {SANDBOX: True}
    for i, key in enumerate(EXCEPTIONS):
        if mask & (1 << i):
            entitlements["com.apple.security.cs." + key] = True
    digest = sign(service, entitlements, work)
    sign(app, {}, work)
    subprocess.run(["codesign", "--verify", "--strict", "--deep", app], check=True)
    return f'identifier "{WORKER}" and cdhash H"{digest}"'


def release(work, app, checks):
    archive = work / "Probe.zip"
    subprocess.run(["ditto", "-c", "-k", "--keepParent", app, archive], check=True)
    sums = subprocess.check_output(["shasum", "-a", "256", archive.name], cwd=work)
    (work / "SHA256SUMS").write_bytes(sums)
    subprocess.run(["shasum", "-a", "256", "-c", "SHA256SUMS"], cwd=work, check=True)
    print(sums.decode().strip())
    checks["ZIP checksum"] = True
    target = work / "extracted"
    target.mkdir()
    subprocess.run(["ditto", "-x", "-k", archive, target], check=True)
    copy = target / app.name
    for label in ["Extracted", "Quarantined"]:
        if label == "Quarantined":
            tag = f"0081;{int(time.time()):x};RenkanProbe;{uuid.uuid4()}"
            subprocess.run(["xattr", "-w", "com.apple.quarantine", tag, copy], check=True)
            actual = subprocess.check_output(["xattr", "-p", "com.apple.quarantine", copy], text=True)
            checks["Quarantine attribute read back"] = actual.strip() == tag
        code = subprocess.run(["codesign", "--verify", "--deep", "--strict", copy], capture_output=True)
        checks[label + " signature"] = code.returncode == 0
        result = subprocess.run(["spctl", "--assess", "--type", "execute", "-vv", copy],
                                capture_output=True, text=True)
        detail = (result.stdout + result.stderr).replace(str(copy), "Probe.app").strip()
        print(label, "codesign", code.returncode, "spctl", result.returncode, detail)
        checks[label + " spctl rejection"] = (True if result.returncode and "rejected" in detail
                                               else False if not result.returncode else None)
    size = sum(p.stat().st_size for p in work.rglob("*") if p.is_file())
    print("Peak build bytes", size)
    if size > 150_000_000:
        raise RuntimeError("Build exceeds budget")


def gone(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return True
    return False


def kill_member(pid, group, binary):
    try:
        if gone(pid):
            return False
        if pid not in running(binary) or os.getpgid(pid) != group:
            if gone(pid):
                return False
            raise RuntimeError("Process identity changed")
        os.kill(pid, signal.SIGKILL)
        return True
    except ProcessLookupError:
        return False


def jvm_started(java, stderr):
    if java is None:
        return False if "XPC failure" in stderr else None
    if java["status"] or java["loadError"]:
        return False
    return True if java["startupNs"] > 0 and java["message"] == "A read java.base" else None


def wait_exit(pids, seconds):
    deadline = time.monotonic() + seconds
    alive = set(pids)
    while alive:
        alive = {pid for pid in alive if not gone(pid)}
        if not alive or time.monotonic() >= deadline:
            break
        time.sleep(0.05)
    return alive


def apple_denied(status, live):
    return {-1743: True, 0: False}.get(status) if live else None


def owns_group(rows, worker, child, binary):
    members = [(pid, ppid, path) for pid, ppid, group, path in rows if group == worker]
    return (child > 1 and worker > 1 and worker != child
            and {pid for pid, _, _ in members} == {worker, child}
            and all(path == str(binary) for _, _, path in members)
            and (child, worker, str(binary)) in members)


def group_snapshot():
    output = subprocess.check_output(["ps", "-ww", "-axo", "pid=,ppid=,pgid=,comm="], text=True)
    for line in output.splitlines():
        fields = line.split(None, 3)
        if len(fields) == 4:
            yield int(fields[0]), int(fields[1]), int(fields[2]), fields[3]


def supervise(args, binary, mode, checks):
    label = "Supervisor stopped worker and child " + (
        "on cancellation" if mode == "groupCancel" else "after parent death")
    checks[label] = None
    with subprocess.Popen(args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as parent:
        try:
            events = [json.loads(parent.stdout.readline()) for _ in range(3)]
            event, java, entered = events
            print(mode, "parent", parent.pid, events, flush=True)
            worker, child = event["pid"], entered["child"]
            if not all(enforcement(event).values()) or not java["headless"] or not java["startupNs"] or java["message"] != "A read java.base":
                raise RuntimeError("Missing sandboxed JVM")
            isolated = (event["checks"]["groupError"] == 0 and event["checks"]["group"] == worker
                        and entered["live"] and owns_group(group_snapshot(), worker, child, binary))
            checks["Exclusive test group " + mode] = bool(isolated)
            if not isolated:
                raise RuntimeError("Unverified group, refusing to signal")
            start = time.monotonic()
            parent.stdin.write("G")
            parent.stdin.flush()
            if mode == "groupDeath" and parent.wait(timeout=3) != -signal.SIGKILL:
                raise RuntimeError("Missing parent death")
            signalled = [pid for pid in (child, worker) if kill_member(pid, worker, binary)]
            outstanding = wait_exit([worker, child], max(0, 2 - (time.monotonic() - start)))
            elapsed = time.monotonic() - start
            if mode == "groupCancel":
                parent.stdin.write("D")
                parent.stdin.flush()
                if parent.wait(timeout=3) != 0:
                    raise RuntimeError("Unexpected parent exit")
            print(mode, "signalled", signalled, "survivors", sorted(outstanding), "elapsed", elapsed)
            checks[label] = not outstanding and elapsed <= 2
            if outstanding:
                raise RuntimeError("Surviving group members")
        finally:
            if parent.poll() is None:
                parent.kill()
                parent.wait()


def measure_candidates(work, parent, service, requirement, mode, checks):
    token = PARENT + "." + uuid.uuid4().hex
    if mode == "boards":
        seed, _ = trial(work, parent, requirement, "boards", checks, token)
        switched, _ = trial(work, parent, requirement, "switch", checks, token)
        policies = [run["checks"].get("generalPolicy") for run in (seed, switched)]
        checks["General board always-deny policy"] = (
            all(value == 3 for value in policies) if all(value in (2, 3) for value in policies) else None)
        for key, label in [("known", "Parent release removed known marker"),
                           ("other", "Parent release removed other marker")]:
            checks[label] = (not switched["checks"][key] if seed["checks"][key]
                             and seed["pid"] != switched["pid"] else None)
        return
    binary = service / "Contents/MacOS/service"
    links = subprocess.check_output(["otool", "-L", binary], text=True)
    print("Worker dependencies", *links.splitlines()[1:], sep="\n")
    checks["Worker has no direct AppKit link"] = "AppKit.framework" not in links
    event, java = trial(work, parent, requirement, "headless", checks, token)
    checks["Headless JVM without java.desktop"] = java["headless"]
    checks["NSPasteboard class absent at JVM startup"] = not java["appKitClass"]
    checks["Headless worker cannot read named marker"] = False if java["marker"] else None
    for method in ("PID", "Bundle"):
        checks["Apple Events denied for live Finder via " + method] = apple_denied(
            event["checks"].get("apple" + method), event["finder"] > 1)
    checks["Spawn denied"] = {errno.EPERM: True, errno.EACCES: True, 0: False}.get(
        event["checks"]["spawnError"])
    state_token = PARENT + "." + uuid.uuid4().hex
    first, written = trial(work, parent, requirement, "headlessSeed", checks, state_token)
    second, observed = trial(work, parent, requirement, "headlessSwitch", checks, state_token)
    seeded = (first["pid"] != second["pid"] and written["marker"] and written["headless"]
              and observed["headless"] and not written["appKitClass"] and not observed["appKitClass"])
    checks["Headless named board empty on this switch"] = (
        observed["boardCount"] == 0 if seeded and observed["boardStatus"] == 0 else None)
    event, _ = trial(work, parent, requirement, "watch", checks)
    checks["Parent NOTE_EXIT watcher registered"] = event["checks"]["watchError"] == 0
    proof = CONTAINER / "Data/note-exit"
    checks["Watcher observed parent exit"] = (
        proof.is_file() and not proof.is_symlink() and proof.read_bytes() == b"1")
    for scenario in ("groupCancel", "groupDeath"):
        wipe()
        canary = work / "library.db"
        value = uuid.uuid4().hex
        canary.write_text(value)
        supervise([parent, requirement, canary, value, scenario, token, "0", "0"],
                  binary, scenario, checks)


def trial(work, parent, requirement, mode, checks, token="", ports=(0, 0)):
    wipe()
    value = uuid.uuid4().hex
    canary = work / "library.db"
    canary.write_text(value)
    args = [parent, requirement, canary, value, mode, token or uuid.uuid4().hex, *map(str, ports)]
    result = subprocess.run(args, capture_output=True, text=True, timeout=35)
    events = [json.loads(s) for s in result.stdout.splitlines() if s.startswith("{")]
    print(mode, result.returncode, str(events).replace(str(work), "<build>"), result.stderr[-300:], flush=True)
    if not events:
        raise RuntimeError("No live service evidence")
    event = events[0]
    pid = event["pid"]
    if mode in ("timeout", "death", "watch", "restart") and len(events) != 3:
        raise RuntimeError("Missing lifecycle evidence")
    checks["Nested service identifier and CDHash"] = True
    checks.update(enforcement(event))
    if not all(enforcement(event).values()):
        raise RuntimeError("Native enforcement failed")
    if mode in ("timeout", "death", "watch") and len(events) == 3:
        lifecycle(mode, pid, events[2], result.returncode, checks,
                  parent.parents[1] / "XPCServices" / (WORKER + ".xpc") / "Contents/MacOS/service")
    elif wait_exit([pid], 4):
        raise RuntimeError("Worker still running")
    if mode == "restart" and len(events) == 3:
        info = events[2]
        if wait_exit([info["newPID"]], 4):
            raise RuntimeError("Restarted worker remains")
        checks["Second client refused"] = info["second"]
        checks["Second start refused"] = info["replay"]
        checks["OS restart"] = info["newPID"] != pid
        checks["Stale admission refused after restart"] = checks["OS restart"] and info["stale"]
    if mode == "native":
        return event, None
    java = events[1] if len(events) > 1 else None
    if mode == "variant":
        return event, jvm_started(java, result.stderr)
    expected = "B read java.base" if mode in ("B", "switch", "headlessSwitch") else "A read java.base"
    ok = bool(java and java["startupNs"] > 0 and java["message"] == expected)
    if not ok or result.returncode != (-9 if mode in ("death", "watch") else 0):
        raise RuntimeError("Incomplete trial " + mode)
    return event, java if ok else None


def lifecycle(mode, pid, info, status, checks, binary):
    children = [info["child"]] if info["live"] else []
    outstanding = wait_exit([pid, *children], 2)
    print("Survivors before cleanup", sorted(outstanding), flush=True)
    for recorded in outstanding:
        state = subprocess.run(["ps", "-p", str(recorded), "-o", "state="], capture_output=True, text=True)
        print("PID", recorded, "state", state.stdout.strip())
        if state.stdout.strip().startswith("Z"):
            raise RuntimeError("Cannot count a zombie as a live descendant")
    if status == (-9 if mode in ("death", "watch") else 0):
        suffix = " after parent death" if mode in ("death", "watch") else " on cancellation"
        checks["Child creation denied" + suffix] = False if children else (
            True if info["error"] in (errno.EPERM, errno.EACCES) else None)
        checks["Blocked worker gone" + suffix] = pid not in outstanding
        checks["Descendants gone" + suffix] = descendants(children, outstanding)
    for recorded in outstanding:
        if recorded in running(binary):
            os.kill(recorded, signal.SIGKILL)
    if wait_exit(outstanding, 3):
        raise RuntimeError("Recorded PIDs remain")


def permissions(work, parent, requirement, checks):
    fixtures = {"stage": "Staged page", "archive": "Archive path", "sibling": "Sibling",
                "backup": "Backup", "source": "Source secret", "temp": "Parent scratch",
                "preferences": "Parent preferences file", "diagnostics": "JVM diagnostic file"}
    token = uuid.uuid4().hex
    for filename in fixtures:
        path = work / filename
        path.write_text(token)
        if path.read_text() != token:
            raise RuntimeError("Unreadable fixture")
    pipe = work / "fifo"
    os.mkfifo(pipe)
    with socket.socket() as server, socket.socket(type=socket.SOCK_DGRAM) as dns, \
            socket.socket(type=socket.SOCK_DGRAM) as outbound, os.fdopen(os.open(pipe, os.O_RDWR | os.O_NONBLOCK), "rb+", buffering=0) as fifo:
        server.bind(("127.0.0.1", 0))
        server.listen()
        dns.bind(("127.0.0.1", 0))
        dns.settimeout(1)
        with socket.create_connection(server.getsockname(), timeout=1):
            server.accept()[0].close()
        outbound.connect(("192.0.2.1", 443))
        dns.sendto(b"probe", dns.getsockname())
        if dns.recv(5) != b"probe" or fifo.write(b"x") != 1 or fifo.read(1) != b"x":
            raise RuntimeError("Local control failed")
        keychain = work / "test.keychain-db"
        subprocess.run(["security", "create-keychain", "-p", token, keychain], check=True)
        try:
            subprocess.run(["security", "add-generic-password", "-a", token, "-s", "probe",
                            "-T", parent, "-T", "/usr/bin/security", "-w", token, keychain], check=True)
            actual = subprocess.check_output(["security", "find-generic-password", "-a", token,
                                              "-s", "probe", "-w", keychain], text=True)
            if actual.strip() != token:
                raise RuntimeError("Synthetic keychain item unavailable")
            ports = server.getsockname()[1], dns.getsockname()[1]
            event, _ = trial(work, parent, requirement, "controls", checks, token, ports)
        finally:
            subprocess.run(["security", "delete-keychain", keychain], check=True)
            if not absent(keychain):
                raise RuntimeError("Keychain remains")
            checks["Temporary keychain deleted"] = True
    data = event["checks"]
    for key, name in {**fixtures, "fifo": "FIFO", "network": "Non-loopback UDP connect",
                      "loopback": "Loopback TCP", "dns": "Local test DNS datagram"}.items():
        checks[name + " denied"] = {errno.EPERM: True, errno.EACCES: True, 0: False}.get(data[key])
    checks["No inherited DB descriptor"] = data["handles"] == 0
    checks["Named pasteboard inaccessible"] = not data["paste"]
    checks["Apple Events denied"] = {-1743: True, 0: False}.get(data["apple"])
    checks["Temporary keychain item inaccessible"] = (
        {0: False, -25293: True, -25308: True, -25300: True, -34018: True}.get(data["item"])
        if event["parentItem"] == 0 else None)


def measure(work, parent, service, app, checks, mode, mask):
    if mode == "native":
        trial(work, parent, seal(work, app, service, 0), "native", checks)
        return
    if mode == "jvm":
        matrix = {}
        for i in range(8):
            requirement = seal(work, app, service, i)
            _, matrix[i] = trial(work, parent, requirement, "variant", checks)
            print("Matrix", matrix, flush=True)
        mask = minimum(matrix)
        if mask is None:
            if None in matrix.values():
                raise RuntimeError("Inconclusive entitlement trial")
            checks["Sandboxed JVM startup"] = False
            return
        print("Minimum mask", mask)
    requirement = seal(work, app, service, mask)
    checks["Signed entitlement inventory"] = True
    if mode in ("boards", "headless"):
        measure_candidates(work, parent, service, requirement, mode, checks)
        return
    if mode == "jvm":
        pids, times = [], []
        for source in ("A", "B", "A", "B", "A"):
            event, java = trial(work, parent, requirement, source, checks)
            pids.append(event["pid"])
            times.append(java["startupNs"] / 1e6)
        print("JVM ms", times, "PIDs", pids)
        checks["Sandboxed JVM startup"] = True
        checks["Runtime read and Java reply"] = True
        checks["Fresh JVM on each synthetic switch"] = len(set(pids)) == 5
        checks["Service PID gone after disconnect"] = True
        return
    token = uuid.uuid4().hex
    (work / "outside").write_text(token)
    seed, _ = trial(work, parent, requirement, "seed", checks, token)
    next_run, _ = trial(work, parent, requirement, "inspect", checks, token)
    before, after = seed["checks"], next_run["checks"]
    for key, label in (("scratch", "Scratch"), ("previous-source", "Service canary in Data")):
        checks[label + " gone after forced exit and wipe"] = (
            after[key] == errno.ENOENT if before.get(key) else None)
    for key, label in (("prefs", "Preference"), ("board", "Named pasteboard marker outside Data")):
        checks[label + " gone after forced exit and wipe"] = not after[key] if before.get(key) else None
    checks["Previous external file denied"] = after["outside"] in (errno.EPERM, errno.EACCES)
    for scenario in ("restart", "timeout", "death"):
        trial(work, parent, requirement, scenario, checks)
    permissions(work, parent, requirement, checks)


def run(work, mode, jdk, checks, mask):
    app = work / "Probe.app"
    service = app / "Contents/XPCServices" / (WORKER + ".xpc")
    parent = bundle(app, "parent", PARENT, PARENT, jdk, mode)
    child = bundle(service, "service", WORKER, PARENT, jdk, mode)
    if jdk:
        package_runtime(work, service, jdk)
        checks["Packaged java.base signatures"] = True
    if mode in ("release", "build"):
        seal(work, app, service, mask)
        if mode == "release":
            release(work, app, checks)
        return
    try:
        measure(work, parent, service, app, checks, mode, mask)
    finally:
        for binary in (parent, child):
            for pid in list(running(binary)):
                if pid in running(binary):
                    print("Cleanup PID", pid)
                    os.kill(pid, signal.SIGKILL)
                    if wait_exit([pid], 3):
                        raise RuntimeError("Process remains")
        subprocess.run([LS, "-u", app], capture_output=True)
        entries = subprocess.check_output([LS, "-dump"])
        checks["LaunchServices entry absent"] = str(app).encode() not in entries
        wipe()
        checks["Fixed Data empty"] = True


def report(checks):
    for name, result in checks.items():
        print("UNVERIFIED" if result is None else "PASS" if result else "FAIL", name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    for key in ("native", "build-only", "jvm", "controls", "release", "boards", "headless"):
        group.add_argument("--" + key, dest="mode", action="store_const", const=key.split("-")[0])
    parser.add_argument("--jdk", type=Path, default=os.getenv("JAVA_HOME"))
    parser.add_argument("--mask", type=int, choices=range(8), default=5)
    args = parser.parse_args()
    if not args.mode:
        record = json.loads((ROOT / "measurement.json").read_text())
        print("Recorded results", record["host"], record["runtime"])
        for name, evidence in record["candidates"].items():
            print("Candidate", name, evidence["serviceCDHash"])
            report(evidence["checks"])
        print("Baseline", record["serviceCDHash"])
        print("JVM startup ms", record["startupMs"])
        print("Worker entitlements", *record["serviceEntitlements"])
        for mask, outcome in enumerate(record["startupByMask"]):
            print("Mask", mask, outcome)
        report(record["checks"])
        for name, detail in record["unverified"].items():
            status = "UNVERIFIED: manual" if name == "Open Anyway" else "UNVERIFIED"
            print(status, name, detail, sep=" | ")
        for name, detail in record["developerID"].items():
            print("UNVERIFIED: needs Developer ID", name, detail, sep=" | ")
        return 0
    if args.mode != "native" and not args.jdk:
        parser.error("Set JAVA_HOME or pass --jdk")
    BUILD.mkdir(exist_ok=True)
    checks = {}
    with (BUILD / "probe.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        try:
            with tempfile.TemporaryDirectory(dir=BUILD) as work:
                run(Path(work), args.mode, None if args.mode == "native" else args.jdk, checks, args.mask)
            checks["Build and canary removed"] = absent(Path(work))
        finally:
            report(checks)
    return int(False in checks.values())


if __name__ == "__main__":
    sys.exit(main())
