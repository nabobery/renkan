#!/usr/bin/env python3
"""Build and measure a disposable nested macOS XPC service."""
import argparse
import errno
import json
import os
from pathlib import Path
import plistlib
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parent
LS = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
SANDBOX = "com.apple.security.app-sandbox"
CS_RUNTIME = 0x10000


def enforcement(event):
    return {
        "Parent reads home canary in place": event["parent"] == 0 and event["read"],
        "Live service sandbox": event["sandbox"] == 1,
        "Service denied same home canary": event["error"] in (errno.EPERM, errno.EACCES),
        "Live service hardened runtime": bool(event["flags"] & CS_RUNTIME),
    }


def bundle(path, name, identifier, parent):
    contents = path / "Contents"
    binary = contents / "MacOS" / name
    binary.parent.mkdir(parents=True)
    info = dict(CFBundleExecutable=name, CFBundleIdentifier=identifier, CFBundleVersion="1",
                CFBundlePackageType="APPL" if name == "parent" else "XPC!")
    if name == "service":
        info["XPCService"] = dict(ServiceType="Application", RunLoopType="dispatch_main")
    (contents / "Info.plist").write_bytes(plistlib.dumps(info))
    subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Wall", "-Wextra", "-Werror",
                    "-Wno-unused-parameter", "-framework", "Foundation", "-mmacosx-version-min=14",
                    f'-DPARENT_ID="{parent}"', ROOT / f"{name}.m", "-o", binary], check=True)
    return binary


def sign(path, entitlements, work):
    plist = work / "entitlements.plist"
    plist.write_bytes(plistlib.dumps(entitlements))
    subprocess.run(["codesign", "--force", "-s", "-", "--options", "runtime",
                    "--entitlements", plist, path], check=True)
    subprocess.run(["codesign", "--verify", "--strict", path], check=True)
    actual = subprocess.check_output(["codesign", "-d", "--entitlements", ":-", path])
    if (plistlib.loads(actual) if actual else {}) != entitlements:
        raise RuntimeError("Unexpected signed entitlements")
    detail = subprocess.check_output(["codesign", "-dvvv", path], stderr=subprocess.STDOUT, text=True)
    if "runtime" not in detail or "Signature=adhoc" not in detail:
        raise RuntimeError("Expected hardened ad-hoc signature")
    digest = re.search(r"^CDHash=([a-f0-9]+)$", detail, re.M)[1]
    print(path.name, digest, entitlements, flush=True)
    return digest


def absent(path):
    try:
        path.lstat()
    except FileNotFoundError:
        return True
    return False


def running(binary):
    output = subprocess.check_output(["ps", "-axo", "pid=,comm="], text=True)
    for line in output.splitlines():
        fields = line.split(None, 1)
        if len(fields) == 2 and fields[1] == str(binary):
            yield int(fields[0])


def cleanup(app, binaries, paths, identifier, checks):
    forced = False
    for binary in binaries:
        for pid in list(running(binary)):
            print("Waiting for recorded PID", pid)
            deadline = time.monotonic() + 3
            while pid in running(binary):
                if time.monotonic() > deadline:
                    forced = True
                    os.kill(pid, signal.SIGKILL)
                    break
                time.sleep(0.05)
    result = subprocess.run([LS, "-u", app], capture_output=True)
    if result.returncode:
        print("lsregister -u returned", result.returncode, "checking registration directly")
    registered = identifier.encode() in subprocess.check_output([LS, "-dump"])
    checks["LaunchServices entry absent"] = not registered
    checks["Normal service exit"] = not forced
    if any(list(running(binary)) for binary in binaries):
        raise RuntimeError("Probe process remains")
    checks["Container removed"] = False
    for path in paths:
        if not absent(path):
            if path.parent.name == "Application Scripts":
                path.rmdir()
            else:
                shutil.rmtree(path)
        if not absent(path):
            raise RuntimeError(f"Cleanup incomplete for {path}")
    checks["Container removed"] = True


def run(work, home, checks):
    identifier = "app.renkan.test.machost.r" + uuid.uuid4().hex
    print("Run", identifier, flush=True)
    worker = identifier + ".worker"
    app = work / "Probe.app"
    service = app / "Contents/XPCServices" / (worker + ".xpc")
    parent = bundle(app, "parent", identifier, identifier)
    child = bundle(service, "service", worker, identifier)
    digest = sign(service, {SANDBOX: True}, work)
    sign(app, {}, work)
    checks["Native signatures and entitlement inventory"] = True
    canary = home / "library.db"
    value = uuid.uuid4().hex
    canary.write_text(value)
    paths = [Path.home() / "Library" / folder / name
             for name in (identifier, worker) for folder in ("Application Scripts", "Containers")]
    if not all(absent(p) for p in paths):
        raise RuntimeError("Refusing to reuse an existing identifier")
    try:
        requirement = f'identifier "{worker}" and cdhash H"{digest}"'
        result = subprocess.check_output([parent, requirement, canary, value], timeout=25, text=True)
        event = json.loads(result)
        print(event)
        checks["Nested service identifier and CDHash"] = True
        checks.update(enforcement(event))
    finally:
        cleanup(app, (parent, child), paths, identifier, checks)


AD_HOC = [
    "Native signatures and entitlement inventory", "Nested service identifier and CDHash",
    "Parent reads home canary in place", "Live service sandbox",
    "Service denied same home canary", "Live service hardened runtime",
    "Packaged java.base signatures", "Sandboxed JVM startup", "Java runtime read and reply",
    "Parent staged pages", "Picked archive path", "Sibling file", "Backup", "Source secret",
    "User-selected file grant", "Network", "Loopback", "Test DNS", "Inherited handles",
    "Pasteboard", "Apple Events", "Local IPC", "Child creation", "Parent preferences",
    "Parent temp", "JVM diagnostics", "Temporary Keychain item", "Second client refused",
    "OS restart", "Single admission after restart", "Fresh JVM on source switch",
    "Prior scratch inaccessible after forced exit", "Prior preferences inaccessible after forced exit",
    "Prior container data inaccessible after forced exit", "Non-returning call terminated",
    "Descendants terminated", "Service and descendants gone after parent death",
    "Normal service exit", "LaunchServices entry absent", "Home canary and build removed",
    "Container removed",
]
TEAM = [
    "Shipping peer identity", "Same-team JVM library validation", "Shipping JIT requirements",
    "Shipping unsigned executable memory requirements", "Keychain access groups",
    "Notarization", "Gatekeeper on clean install",
]


def report(checks):
    print("Result      Team ID   Control")
    for name in AD_HOC + TEAM:
        ok = checks.get(name)
        status = "UNVERIFIED" if ok is None else "PASS" if ok else "FAIL"
        print(f'{status:12}{"Yes" if name in TEAM else "No":10}{name}')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--native", action="store_true", help="Run on a disposable Mac only")
    args = parser.parse_args()
    if not args.native:
        record = json.loads((ROOT / "measurement.json").read_text())
        print("Recorded native run only", record["host"], record["event"])
        report({**record["checks"], **enforcement(record["event"])})
        return 0
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    checks = {}
    try:
        with tempfile.TemporaryDirectory(dir=build) as work, \
                tempfile.TemporaryDirectory(dir=Path.home(), prefix=".renkan-canary-") as home:
            run(Path(work), Path(home), checks)
        checks["Home canary and build removed"] = absent(Path(home)) and absent(Path(work))
    finally:
        report(checks)
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
