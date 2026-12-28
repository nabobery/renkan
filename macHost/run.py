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


def bundle(path, name, identifier, parent, jdk):
    contents = path / "Contents"
    binary = contents / "MacOS" / name
    binary.parent.mkdir(parents=True)
    info = dict(CFBundleExecutable=name, CFBundleIdentifier=identifier, CFBundleVersion="1",
                CFBundlePackageType="APPL" if name == "parent" else "XPC!")
    if name == "service":
        info["XPCService"] = dict(ServiceType="Application", RunLoopType="dispatch_main")
    (contents / "Info.plist").write_bytes(plistlib.dumps(info))
    extra = ["-DWITH_JVM"] if jdk else []
    if jdk and name == "service":
        extra += ["-I", jdk / "include", "-I", jdk / "include/darwin", ROOT / "jvm.m"]
    subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Wall", "-Wextra", "-Werror",
                    "-Wno-unused-parameter", "-framework", "Foundation", "-mmacosx-version-min=14",
                    f'-DPARENT_ID="{parent}"', *extra, ROOT / f"{name}.m", "-o", binary], check=True)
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
    if not re.search(r"flags=0x[0-9a-f]+\(.*runtime.*\)", detail) or "Signature=adhoc" not in detail:
        raise RuntimeError("Expected hardened ad-hoc signature")
    digest = re.search(r"^CDHash=([a-f0-9]+)$", detail, re.M)[1]
    print(path.relative_to(work) if path.is_file() else path.name, digest, entitlements, flush=True)
    return digest


def package_runtime(work, service, jdk):
    resources = service / "Contents/Resources"
    resources.mkdir()
    runtime = resources / "runtime"
    version = subprocess.check_output([jdk / "bin/jlink", "--version"], text=True).strip()
    if not version.startswith("21."):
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
    if any(list(running(binary)) for binary in binaries):
        raise RuntimeError("Probe process remains")
    checks["Service PID gone after disconnect"] = not forced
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


def run(work, home, checks, jdk):
    identifier = "app.renkan.test.machost.r" + uuid.uuid4().hex
    print("Run", identifier, flush=True)
    worker = identifier + ".worker"
    app = work / "Probe.app"
    service = app / "Contents/XPCServices" / (worker + ".xpc")
    parent = bundle(app, "parent", identifier, identifier, jdk)
    child = bundle(service, "service", worker, identifier, jdk)
    if jdk:
        package_runtime(work, service, jdk)
        checks["Packaged java.base signatures"] = True
    digest = sign(service, {SANDBOX: True}, work)
    sign(app, {}, work)
    subprocess.run(["codesign", "--verify", "--strict", "--deep", app], check=True)
    checks["Native signatures and entitlement inventory"] = True
    size = sum(p.stat().st_size for p in work.rglob("*") if p.is_file())
    print("Build bytes", size)
    if size > 150_000_000:
        raise RuntimeError("Build exceeds size budget")
    if home is None:
        return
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
        event, *java = map(json.loads, result.splitlines())
        print(event)
        checks["Nested service identifier and CDHash"] = True
        checks.update(enforcement(event))
        if jdk and all(checks.values()):
            if len(java) != 1:
                raise RuntimeError("Expected one JVM result")
            print(java[0])
            checks["Sandboxed JVM startup"] = java[0]["startupNs"] > 0
            if checks["Sandboxed JVM startup"]:
                checks["Java runtime read and reply"] = java[0]["message"] == "read java.base"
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
    "Service PID gone after disconnect", "LaunchServices entry absent", "Home canary and build removed",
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
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--native", action="store_true", help="Native test on a disposable Mac only")
    mode.add_argument("--build-only", action="store_true", help="Sign and verify without launching")
    mode.add_argument("--jvm", action="store_true", help="JVM test on a disposable Mac only")
    parser.add_argument("--jdk", type=Path, default=os.getenv("JAVA_HOME"))
    args = parser.parse_args()
    if not (args.native or args.build_only or args.jvm):
        record = json.loads((ROOT / "measurement.json").read_text())
        print("Recorded native run", record["host"], record["event"])
        print("Separate build only", record["package"])
        print("Cleanup failure", record["cleanupError"])
        report({**record["checks"], **enforcement(record["event"])})
        return 0
    if not args.native and not args.jdk:
        parser.error("Set JAVA_HOME or pass --jdk")
    build = ROOT / "build"
    build.mkdir(exist_ok=True)
    checks = {}
    try:
        with tempfile.TemporaryDirectory(dir=build) as work:
            if args.build_only:
                run(Path(work), None, checks, args.jdk)
            else:
                with tempfile.TemporaryDirectory(dir=Path.home(), prefix=".renkan-canary-") as home:
                    run(Path(work), Path(home), checks, None if args.native else args.jdk)
                checks["Home canary and build removed"] = absent(Path(home))
        if not absent(Path(work)):
            raise RuntimeError("Build remains")
    finally:
        report(checks)
    return 0 if all(checks.values()) else 1


if __name__ == "__main__":
    sys.exit(main())
