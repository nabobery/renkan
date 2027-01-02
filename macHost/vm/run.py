#!/usr/bin/env python3
"""Build and measure the Linux guest prototype. Without a mode it prints the recorded results."""
import argparse
import ctypes
import errno
import hashlib
import json
import os
from pathlib import Path
import plistlib
import queue
import re
import shutil
import signal
import statistics
import subprocess
import sys
import tempfile
import threading
import time

import fetch
import images

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
BIN = BUILD / "bin"
SHARE = BUILD / "share"
OUT = SHARE / "out"
ASSETS = BUILD / "assets"
MEASUREMENT = ROOT / "measurement.json"
VIRTUALIZATION = "com.apple.security.virtualization"
KERNEL_SOURCE = "linux-6.18.71"
SHARE_INPUTS = {
    "kernel-source": f"{KERNEL_SOURCE}.tar.xz",
    "alpine-minirootfs": "alpine-minirootfs.tar.gz",
    "temurin-jdk": "temurin-jdk.tar.gz",
}
COMMON_SOURCES = ("build.sh", "install.sh", "buildenv-packages", "buildenv.lock")
STEP_SOURCES = {"kernel": ("kernel.config", "kernel.fragment"), "rootfs": ("init.c", "vscan.c", "Probe.java")}
GUEST_FILES = (*COMMON_SOURCES, *STEP_SOURCES["kernel"], *STEP_SOURCES["rootfs"])
GUEST_OUTPUTS = {"kernel": "Image.{}", "rootfs": "root.{}.img"}


def signed_entitlements(path):
    actual = subprocess.check_output(["codesign", "-d", "--entitlements", "-", "--xml", path], stderr=subprocess.DEVNULL)
    return plistlib.loads(actual) if actual.strip() else {}


def signature(path):
    detail = subprocess.check_output(["codesign", "-dvvv", path], stderr=subprocess.STDOUT, text=True)
    return {
        "adhoc": "Signature=adhoc" in detail,
        "runtime": bool(re.search(r"flags=0x[0-9a-f]+\([^)]*runtime[^)]*\)", detail)),
        "cdhash": re.search(r"^CDHash=([0-9a-f]+)$", detail, re.M)[1],
        "identifier": re.search(r"^Identifier=(.+)$", detail, re.M)[1],
    }


OWNER_ID = "app.renkan.test.vmowner"


def sign(path, entitlements, identifier=None):
    plist = BUILD / f"{Path(path).name}.entitlements"
    plist.write_bytes(plistlib.dumps(entitlements))
    named = ["--identifier", identifier] if identifier else []
    subprocess.run(["codesign", "--force", "-s", "-", "--options", "runtime", *named, "--entitlements", plist, path],
                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    subprocess.run(["codesign", "--verify", "--strict", path], check=True)
    if signed_entitlements(path) != entitlements:
        raise RuntimeError(f"Unexpected entitlements on {path}")
    detail = signature(path)
    if not detail["adhoc"] or not detail["runtime"]:
        raise RuntimeError(f"Expected an ad-hoc hardened signature on {path}")
    return detail


def swift(source, output, entitlements, identifier=None):
    output.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(["xcrun", "swiftc", "-O", "-warnings-as-errors", source, "-o", output], check=True)
    return sign(output, entitlements, identifier)


def builder():
    path = BIN / "builder"
    swift(ROOT / "builder/Builder.swift", path, {VIRTUALIZATION: True})
    return path


def prepare_share(paths):
    inputs = SHARE / "in"
    if inputs.exists():
        shutil.rmtree(inputs)
    inputs.mkdir(parents=True)
    for name, target in SHARE_INPUTS.items():
        os.link(paths[name], inputs / target)
    for name in GUEST_FILES:
        source = ROOT / "guest" / name
        shutil.copy2(source, inputs / name)
    (SHARE / "apk-cache").mkdir(exist_ok=True)
    OUT.mkdir(exist_ok=True)


def guest_input_hash(step, source):
    files = COMMON_SOURCES + STEP_SOURCES[step]
    inputs = {name: fetch.sha256(source / name) for name in files}
    for name in ("pins.json", "images.py", "builder/Builder.swift"):
        inputs[name] = fetch.sha256(ROOT / name)
    return hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()


def build_record(output):
    return output.with_name(output.name + ".build.json")


def build_job(step, run, cpus=8, memory_mib=6144, timeout=3600):
    """Boots the build guest once for one step of guest/build.sh and returns its console log."""
    if step not in (*GUEST_OUTPUTS, "config") or not str(run).isdecimal():
        raise ValueError("Expected config, kernel or rootfs and a numeric run")
    paths = fetch.fetch(offline=True)
    images.build_environment(paths, BUILD / "env")
    launcher = builder()
    prepare_share(paths)
    if step in GUEST_OUTPUTS:
        output_path = OUT / GUEST_OUTPUTS[step].format(run)
        build_record(output_path).unlink(missing_ok=True)
        inputs = guest_input_hash(step, SHARE / "in")
    job = SHARE / "job.sh"
    job.write_text(f"#!/bin/sh\nsh /share/in/build.sh {step} {run} 2>&1 | tee /share/out/{step}-{run}.console\n")
    job.chmod(0o755)
    disk = BUILD / "work.img"
    if not disk.exists():
        with open(disk, "wb") as file:
            file.truncate(24 << 30)
    log = BUILD / f"build-{step}-{run}.log"
    started = time.monotonic()
    with open(log, "wb") as output:
        subprocess.run([launcher, "--kernel", BUILD / "env/alpine-Image", "--initrd", BUILD / "env/build-initramfs.cpio",
                        "--share", SHARE, "--disk", disk, "--cpus", str(cpus), "--memory-mib", str(memory_mib),
                        "--cmdline", "console=hvc0 quiet"], stdout=output, stderr=subprocess.STDOUT, timeout=timeout,
                       check=True)
    text = log.read_text(errors="replace")
    if f"build: {step} {run} done" not in text:
        print(text[-6000:])
        raise RuntimeError(f"Build step {step} {run} failed")
    if step in GUEST_OUTPUTS:
        record = dict(inputs=inputs, output=fetch.sha256(output_path))
        build_record(output_path).write_text(json.dumps(record) + "\n")
    print(f"{step} {run} took {time.monotonic() - started:.1f} s")
    return text


def build_owner():
    """Compiles and signs the owner with only the virtualization entitlement, and checks the signature."""
    BIN.mkdir(parents=True, exist_ok=True)
    subprocess.run(["xcrun", "clang", "-Wall", "-Werror", ROOT / "launch.c", "-o", BIN / "launch"], check=True)
    detail = swift(ROOT / "owner/Owner.swift", BIN / "owner", {VIRTUALIZATION: True}, OWNER_ID)
    print("owner", detail["cdhash"], signed_entitlements(BIN / "owner"))
    return detail


def stage_assets():
    """Copies the first of each pair of reproducible guest builds into the assets the owner boots."""
    steps = {"Image": "kernel", "root.img": "rootfs"}
    pairs = {name: tuple(GUEST_OUTPUTS[step].format(i) for i in (1, 2)) for name, step in steps.items()}
    digests = {}
    for name, (first, second) in pairs.items():
        a, b = fetch.sha256(OUT / first), fetch.sha256(OUT / second)
        digests[name] = dict(first=a, second=b, identical=a == b, bytes=(OUT / first).stat().st_size)
        if a != b:
            raise ValueError(f"{name} builds differ")
    for name, pair in pairs.items():
        inputs = guest_input_hash(steps[name], ROOT / "guest")
        expected = dict(inputs=inputs, output=digests[name]["first"])
        for output in pair:
            record = build_record(OUT / output)
            if not record.is_file() or json.loads(record.read_text()) != expected:
                raise ValueError(f"{output} has missing or stale build evidence. Rebuild the {steps[name]} pair.")
    ASSETS.mkdir(parents=True, exist_ok=True)
    for name, (first, _) in pairs.items():
        (ASSETS / name).unlink(missing_ok=True)
        shutil.copy2(OUT / first, ASSETS / name)
        os.chmod(ASSETS / name, 0o444)
    print(json.dumps(digests, indent=2))
    return digests


XPC = "com.apple.Virtualization.VirtualMachine"
_libproc = ctypes.CDLL("/usr/lib/libproc.dylib", use_errno=True)


class Inconclusive(RuntimeError):
    pass


def responsible_pid(pid):
    query = getattr(ctypes.CDLL(None), "responsibility_get_pid_responsible_for_pid", None)
    return query(pid) if query else None


def pid_path(pid):
    buffer = ctypes.create_string_buffer(4096)
    ctypes.set_errno(0)
    if _libproc.proc_pidpath(pid, buffer, len(buffer)) > 0:
        return os.fsdecode(buffer.value)
    if ctypes.get_errno() == errno.ESRCH:
        return None
    raise Inconclusive(f"proc_pidpath failed: errno {ctypes.get_errno()}")


def bsd_info(pid):
    # Darwin PROC_PIDTBSDINFO. The last two uint64 fields are the start time.
    info = (ctypes.c_uint32 * 34)()
    ctypes.set_errno(0)
    if _libproc.proc_pidinfo(pid, 3, ctypes.c_uint64(0), info, ctypes.sizeof(info)) == ctypes.sizeof(info):
        return info[4], tuple(info[-4:])
    if ctypes.get_errno() == errno.ESRCH:
        return None
    raise Inconclusive(f"proc_pidinfo failed: errno {ctypes.get_errno()}")


def identity(pid):
    path = pid_path(pid)
    info = bsd_info(pid) if path else None
    return (path, info[1]) if info else None


def gone(pid, original):
    current = identity(pid)
    if not original or (current and current != original):
        raise Inconclusive("process identity missing or replaced")
    return current is None


def usage(pid):
    """Resident size and physical footprint in bytes, or None once the PID is gone."""
    info = (ctypes.c_uint64 * 64)()
    if _libproc.proc_pid_rusage(int(pid), 2, ctypes.byref(info)) != 0:
        return None
    return info[8], info[9]


def processes():
    rows = []
    for line in subprocess.check_output(["ps", "-axww", "-o", "pid=,ppid=,comm="], text=True).splitlines():
        fields = line.split(None, 2)
        if len(fields) == 3:
            rows.append((int(fields[0]), int(fields[1]), fields[2]))
    return rows


def xpc_processes():
    count = _libproc.proc_listallpids(None, 0)
    if count <= 0:
        raise Inconclusive("cannot size process inventory")
    buffer = (ctypes.c_int * (count + 256))()
    count = _libproc.proc_listallpids(buffer, ctypes.sizeof(buffer))
    if not 0 < count < len(buffer):
        raise Inconclusive("incomplete process inventory")
    found = {}
    for pid in buffer[:count]:
        path = pid_path(pid)
        if path and path.endswith("/" + XPC):
            info = bsd_info(pid)
            if info:
                ppid, started = info
                found[pid, started] = ppid
    return found


def owner_paths():
    return dict(owner=BIN / "owner", kernel=ASSETS / "Image", root=ASSETS / "root.img")


class Run:
    """One parent.py process and the owner and VM process it started, watched from outside."""

    def __init__(self, mode="hello", marker="", block=False, label="run", hold_input=False, paths=None):
        paths = paths or owner_paths()
        self.owner_path = str(paths["owner"].resolve())
        self.before = set(xpc_processes())
        runs = BUILD / "runs"
        runs.mkdir(exist_ok=True)
        self.events_path = runs / f"{label}-{time.time_ns()}.events"
        command = [sys.executable, "-B", str(ROOT / "parent.py"), "--owner", str(paths["owner"]),
                   "--kernel", str(paths["kernel"]), "--root", str(paths["root"]), "--runs", str(runs),
                   "--events", str(self.events_path), "--mode", mode, "--marker", marker]
        if block:
            command.append("--block")
        self.keeper = None
        inherited = ()
        if hold_input:
            reader, self.keeper = os.pipe()
            inherited = (reader, self.keeper)
            command += ["--input-pipe", str(reader), str(self.keeper)]
        self.parent = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                       pass_fds=inherited)
        if hold_input:
            os.close(reader)
        self.lines = queue.Queue()
        self.records = []
        threading.Thread(target=self._read, daemon=True).start()
        self.owner = self.xpc = self.scratch = None
        self.samples = []

    def _read(self):
        try:
            with self.parent.stdout as stream:
                for line in stream:
                    self.lines.put(json.loads(line))
        finally:
            self.lines.put(None)

    def drain(self, timeout=5):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                record = self.lines.get(timeout=0.05)
            except queue.Empty:
                continue
            if record is None:
                return
            self.records.append(record)

    def wait_for(self, event, timeout=30):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                record = self.lines.get(timeout=max(0.01, deadline - time.monotonic()))
            except queue.Empty:
                break
            if record is None:
                raise RuntimeError(f"parent ended before {event}: {self.records[-1:]} {self.events()}")
            self.records.append(record)
            if record["event"] == "launched":
                self.launched = record["monotonic"]
                self.owner, self.scratch = record["owner"], Path(record["scratch"])
            if record["event"] == event:
                return record
        raise TimeoutError(f"no {event} within {timeout} s: {self.records} {self.events()}")

    def find_vm(self, timeout=10):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            inventory = xpc_processes()
            new = inventory.keys() - self.before
            if not new:
                time.sleep(0.001)
                continue
            if len(new) != 1:
                raise Inconclusive("multiple new VM processes")
            (pid, started), = new
            ppid = inventory[pid, started]
            owner, vm = identity(self.owner), identity(pid)
            if not owner or not vm:
                raise Inconclusive("lost owner or VM during attribution")
            if owner[0] != self.owner_path or not vm[0].endswith("/" + XPC) or vm[1] != started:
                raise Inconclusive("process replaced before attribution")
            linked = ppid == self.owner or responsible_pid(pid) == self.owner
            if (owner, vm) != (identity(self.owner), identity(pid)):
                raise Inconclusive("process replaced during attribution")
            if not linked:
                raise Inconclusive("new VM has no verified link to the owner")
            self.owner_identity, self.xpc_identity = owner, vm
            self.xpc = pid
            self.link = "parent" if ppid == self.owner else "responsible"
            return ppid
        raise Inconclusive("no VM observed")

    def check_inventory(self):
        attributed = {(self.xpc, self.xpc_identity[1])} if self.xpc is not None else set()
        if xpc_processes().keys() - self.before - attributed:
            raise Inconclusive("unattributed VM survived the run")

    def sample(self):
        owner, xpc = usage(self.owner) if self.owner else None, usage(self.xpc) if self.xpc else None
        self.samples.append(((time.clock_gettime(time.CLOCK_MONOTONIC) - self.launched) * 1000, owner, xpc))
        return owner, xpc

    def events(self):
        try:
            return [json.loads(line) for line in self.events_path.read_text().splitlines() if line.startswith("{")]
        except FileNotFoundError:
            return []

    def gone(self):
        return gone(self.owner, self.owner_identity), gone(self.xpc, self.xpc_identity)

    def wait_for_exit(self, start):
        owner_ms = xpc_ms = None
        while time.monotonic() - start < 5:
            if owner_ms is None and gone(self.owner, self.owner_identity):
                owner_ms = (time.monotonic() - start) * 1000
            if xpc_ms is None and gone(self.xpc, self.xpc_identity):
                xpc_ms = (time.monotonic() - start) * 1000
            if owner_ms is not None and xpc_ms is not None:
                self.check_inventory()
                return owner_ms, xpc_ms
            time.sleep(0.0005)
        raise Inconclusive("owner or VM exit unconfirmed within 5 s")

    def cleanup(self):
        if self.parent.poll() is None:
            self.parent.kill()
            self.parent.wait()
        self.parent.stdin.close()
        if self.keeper is not None:
            os.close(self.keeper)
        self.recovered = bool(self.scratch and self.scratch.exists())
        if self.recovered:
            shutil.rmtree(self.scratch)


def sampler(run, stop, every=0.005):
    while not stop.is_set():
        run.sample()
        stop.wait(every)


def complete(**settings):
    """Runs one source to its answer and end, sampling memory, and returns the run and the parent's records."""
    run = Run(**settings)
    stop = threading.Event()
    sampling = threading.Thread(target=sampler, args=(run, stop), daemon=True)
    try:
        run.wait_for("launched")
        sampling.start()
        run.vm_parent = run.find_vm()
        run.wait_for("hello")
        run.check_inventory()
        answer = run.wait_for("answer", timeout=90)
        done = run.wait_for("done")
        run.parent.wait(timeout=10)
        run.parent_removed = not run.scratch.exists()
        if done.get("error") or done["exit"] or done["scratchFileLeft"]:
            raise RuntimeError(f"owner did not end cleanly: {done}")
        run.wait_for_exit(time.monotonic())
        run.duration_ms = (time.clock_gettime(time.CLOCK_MONOTONIC) - run.launched) * 1000
        run.ended = True
        return run, answer, done
    finally:
        stop.set()
        if sampling.is_alive():
            sampling.join()
        run.cleanup()


def memory(run):
    observed = [t for t, owner, vm in run.samples if owner or vm]
    together = [t for t, owner, vm in run.samples if owner and vm]
    if not together or not 0 <= observed[0] < observed[-1] <= run.duration_ms:
        raise Inconclusive("missing or inconsistent owner and VM sample times")
    return dict(**peak(run.samples), firstSampleMs=observed[0], lastSampleMs=observed[-1],
                runMs=run.duration_ms, firstPairMs=together[0], lastPairMs=together[-1],
                pairedSamples=len(together))


def peak(samples):
    resident = max((sum(u[0] for u in pair if u) for _, *pair in samples), default=0)
    footprint = max((sum(u[1] for u in pair if u) for _, *pair in samples), default=0)
    return dict(residentBytes=resident, footprintBytes=footprint, samples=len(samples))


def event(run, name):
    return [record for record in run.events() if record["event"] == name]


def build_inputs():
    files = ["pins.json", "images.py", "builder/Builder.swift", "owner/Owner.swift", "launch.c",
             "package/probe-resources.gradle", *(f"guest/{name}" for name in GUEST_FILES)]
    return {name: fetch.sha256(ROOT / name) for name in files}


def fingerprint(data):
    identity = dict(host=data["host"], ownerCDHash=data["owner"]["cdhash"], guestBuilds=data["guestBuilds"],
                    buildInputs=data["buildInputs"])
    return hashlib.sha256(json.dumps(identity, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


def measurements():
    return json.loads(MEASUREMENT.read_text()) if MEASUREMENT.exists() else {}


def write_measurements(data):
    MEASUREMENT.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")


def record_build():
    data = dict(host=host(), owner=build_owner(), guestBuilds=stage_assets(), buildInputs=build_inputs())
    current = fingerprint(data)
    for section, value in measurements().items():
        if section.startswith("gate") and value.get("fingerprint") == current:
            data[section] = value
    write_measurements(data)
    return data


def save(data, section, value):
    data[section] = dict(value, fingerprint=fingerprint(data))
    write_measurements(data)


def host():
    product = subprocess.check_output(["sw_vers", "-productVersion"], text=True).strip()
    build = subprocess.check_output(["sw_vers", "-buildVersion"], text=True).strip()
    model = subprocess.check_output(["sysctl", "-n", "hw.model"], text=True).strip()
    xcode = subprocess.check_output(["xcodebuild", "-version"], text=True).splitlines()[0]
    return f"macOS {product} ({build}), {model}, {os.uname().machine}, {xcode}"


def scans_reset(guest):
    for key, cid, last in [("host", 2, 65535), ("local", 1, 1024), ("hypervisor", 0, 1024)]:
        expected = (f"local 3\nerrno 104 Connection reset by peer count {last}\n"
                    f"cid {cid} ports 1-{last} open 0\nexit 0")
        if guest.get(key) != expected:
            return False
    return True


def artifacts():
    return {key: fetch.sha256(path) for key, path in owner_paths().items()}


def gate_owner():
    """Gate 1: one owner, one VM, the listed devices only, one vsock stream and one framed answer."""
    hashes = artifacts()
    detail = signature(BIN / "owner")
    hello, hello_answer, hello_done = complete(mode="hello", label="owner")
    scan, scan_answer, _ = complete(mode="scan", label="scan")
    configured = event(hello, "configured")[0]
    answer = scan_answer["answer"]
    devices = sorted(item.split("=")[1] for item in answer["virtio"].split())
    checks = {
        "Owner has only the virtualization entitlement": signed_entitlements(BIN / "owner") == {VIRTUALIZATION: True},
        "Owner signature is ad hoc with hardened runtime": detail["adhoc"] and detail["runtime"],
        "Framed answer to the open": hello_answer["answer"]["source"] == 1 and "error" not in hello_done,
        "One new VM process per run, owned by launchd": hello.vm_parent == 1 and scan.vm_parent == 1,
        "Owner configured no network, sharing, console, entropy, balloon, graphics, input, audio or USB":
            all(configured[k] == 0 for k in ["network", "sharing", "consoles", "entropy", "balloon",
                                             "graphics", "keyboards", "pointing", "audio", "usb"]),
        "Owner configured two disks and one socket device": configured["storage"] == 2 and configured["sockets"] == 1,
        "Guest sees two block devices and one vsock device only": devices == ["0x0002", "0x0002", "0x0013"],
        "Guest has no network interface but loopback": answer["net"] == "lo",
        "Guest root is read-only squashfs": "/dev/root / squashfs ro," in answer["mounts"],
        "Every scanned port on CIDs 2, 1 and 0 reset the connection": scans_reset(answer),
        "Owner refused the second connection": len(event(scan, "refused")) >= 1,
        "Owner, kernel and root unchanged": artifacts() == hashes,
        "Owner and VM gone after each run": hello.ended and scan.ended,
    }
    result = dict(checks=checks, ownerCDHash=detail["cdhash"], configured=configured, guest=answer,
                  ownerEvents=hello.events(), memory=memory(hello), hashes=hashes,
                  attribution=[hello.link, scan.link])
    return result


def gate_termination(repeats=5):
    """Gate 2: a detached grandchild and a blocked call, then each way the run can end, watched from outside."""
    cases = {}
    for case in ["cancellation", "parentKilled", "ownerKilled", "parentExited", "sigterm"]:
        trials = []
        for _ in range(1 if case in ("parentExited", "sigterm") else repeats):
            run = Run(mode="spawn", block=True, label=case, hold_input=case == "parentExited")
            try:
                run.wait_for("hello")
                run.find_vm()
                answer = run.wait_for("answer")["answer"]
                blocked = run.wait_for("blocked")
                run.check_inventory()
                if any(run.gone()):
                    raise Inconclusive("owner or VM missing before trigger")
                start = time.monotonic()
                if case == "cancellation":
                    run.parent.stdin.write("cancel\n")
                    run.parent.stdin.flush()
                elif case in ("parentKilled", "parentExited"):
                    run.parent.kill()
                else:
                    run.parent.stdin.write("kill\n" if case == "ownerKilled" else "terminate\n")
                    run.parent.stdin.flush()
                owner_ms, xpc_ms = run.wait_for_exit(start)
                run.parent.wait(timeout=10)
                run.drain()
                run.check_inventory()
                leftovers = [pid for pid, _, path in processes() if path in (str(BIN / "owner"),)]
                finish = event(run, "finish")
                trials.append(dict(
                    attribution=run.link, blocked=blocked["event"] == "blocked", grandchildState=answer["grandchildState"],
                    grandchild=answer["grandchild"], grandchildParent=answer["grandchildParent"],
                    grandchildSession=answer["grandchildSession"], ownerGoneMs=owner_ms, vmGoneMs=xpc_ms,
                    ownerReason=finish[0]["reason"] if finish else None,
                    ownerStopped=bool(event(run, "stopped")),
                    parentSawEnd=[r["event"] + (" " + r["error"] if "error" in r else "")
                                  for r in run.records if r["event"] in ("eof", "done", "cancelled")],
                    leftoverOwners=leftovers, newVMs=sorted(set(xpc_processes()) - run.before),
                    scratchLeftByParent=run.scratch.exists(),
                    scratchFileLeftByOwner=next((r["scratchFileLeft"] for r in run.records if r["event"] == "done"),
                                                (run.scratch / "scratch.img").exists()),
                    ownerExit=next((r["exit"] for r in run.records if r["event"] == "done"), None),
                ))
            finally:
                run.cleanup()
            trials[-1]["runnerRecovered"] = run.recovered
        cases[case] = trials
    checks = {
        "Parent exit without stdin EOF reached kqueue": cases["parentExited"][0]["ownerReason"] == "parent-exited",
        "SIGTERM reached owner": cases["sigterm"][0]["ownerReason"] == f"signal-{signal.SIGTERM}",
        "Parent observed owner SIGKILL": all(t["ownerExit"] == -signal.SIGKILL for t in cases["ownerKilled"]),
        "Parent cancelled blocked call": all("cancelled" in t["parentSawEnd"] for t in cases["cancellation"]),
        "Owner unlinked scratch on normal exits": all(not t["scratchFileLeftByOwner"]
            for case, trials in cases.items() if case != "ownerKilled" for t in trials),
    }
    for case, trials in cases.items():
        checks[f"Grandchild detached before {case}"] = all(
            t["grandchildState"] in ("S", "R") and t["grandchildParent"] == "1"
            and t["grandchildSession"] == str(t["grandchild"]) for t in trials)
        checks[f"Owner and VM gone within 5 s after {case}"] = all(
            t["ownerGoneMs"] is not None and t["vmGoneMs"] is not None and max(t["ownerGoneMs"], t["vmGoneMs"]) < 5000
            for t in trials)
        checks[f"No owner or VM left after {case}"] = all(not t["leftoverOwners"] and not t["newVMs"] for t in trials)
    result = dict(checks=checks, cases=cases)
    return result


def differing_properties(first, second):
    """Device tree paths whose size or digest differ between two "path size digest" listings."""
    a, b = ({line.rsplit(" ", 2)[0]: line for line in tree.splitlines()} for tree in (first, second))
    return sorted(key for key in a.keys() | b.keys() if a.get(key) != b.get(key))


def kernel_log_matches(report, *, marker_present):
    return (report.get("kernelLogExit") == 0 and report.get("kernelLogLines", 0) > 0
            and report.get("kernelLogHasMarker") is marker_present)


def gate_state():
    """Gate 3: source A writes a marker everywhere it can; source B, in a new run, looks for it."""
    marker = "renkan-" + os.urandom(12).hex()
    root_before = fetch.sha256(ASSETS / "root.img")
    a, a_answer, _ = complete(mode="write", marker=marker, label="sourceA")
    b, b_answer, _ = complete(mode="read", marker=marker, label="sourceB")
    c, c_answer, _ = complete(mode="scan", label="sourceC")
    trees = [complete(mode="tree", label=f"tree{i}")[1]["answer"]["properties"] for i in (1, 2)]
    differing = differing_properties(*trees)
    written, found = a_answer["answer"], b_answer["answer"]
    control = json.loads(written["control"])
    machines = [event(run, "configured")[0]["machine"] for run in (a, b)]
    checks = {
        "A wrote tmp, scratch, hostname, domain name and kernel log": all(
            written[k] == "ok" for k in ["tmp", "scratch", "hostname", "domainname", "kmsg"]),
        "A saw its own marker (control)": control["domainname"] == marker
            and control["scratchHasMarker"] and kernel_log_matches(control, marker_present=True)
            and control["hostname"] == marker and "/tmp/marker" in control["tmpEntries"],
        "A could not write the root file system or device": "Read-only" in written["rootFile"]
            and written["rootDevice"] != "ok",
        "B found no tmp entries": found["tmpEntries"] == "[]",
        "B scratch is all zeros": found["scratchNonZeroBytes"] == 0 and not found["scratchHasMarker"],
        "B root has no marker": not found["rootHasMarker"],
        "B hostname and domain name are the defaults": found["hostname"] == "guest" and found["domainname"] == "(none)",
        "B kernel log has no marker": kernel_log_matches(found, marker_present=False),
        "Boot IDs differ": written["bootId"] != found["bootId"],
        "Machine identifiers differ": machines[0] != machines[1],
        "Only the KASLR seed differs in the device tree": differing == ["/chosen/kaslr-seed"],
        "All three scanned ranges reset after A": scans_reset(c_answer["answer"]),
        "Root image unchanged": fetch.sha256(ASSETS / "root.img") == root_before,
        "Parent removed scratch directories of A, B and C": all(r.parent_removed for r in (a, b, c)),
    }
    result = dict(checks=checks, marker=marker, sourceA=written, control=control, sourceB=found,
                  sourceC=c_answer["answer"], deviceTreeDiff=differing, machineIdentifiers=machines,
                  scratch={label: dict(parentRemoved=r.parent_removed, runnerRecovered=r.recovered)
                           for label, r in zip("ABC", (a, b, c))})
    return result


def gate_startup(runs=12):
    """Gate 6: time from owner launch to the helper's hello and the open's answer, and host memory."""
    trials = []
    load_before = os.getloadavg()
    for i in range(runs):
        run, answer, _ = complete(mode="hello", label=f"start{i}")
        launched = next(r for r in run.records if r["event"] == "launched")
        hello = next(r for r in run.records if r["event"] == "hello")
        owner = {r["event"]: r["ms"] for r in run.events()}
        trials.append(dict(helloMs=hello["ms"] - launched["launched"], answerMs=answer["ms"] - launched["launched"],
                           ownerExecMs=owner["launch"] - launched["launched"],
                           vmStartedMs=owner["started"] - launched["launched"],
                           connectedMs=owner["connected"] - launched["launched"], **memory(run)))
    idle = Run(mode="hello", block=True, label="idle")
    try:
        idle.wait_for("hello")
        idle.find_vm()
        idle.wait_for("blocked")
        time.sleep(3)
        owner, xpc = idle.sample()
        idle.parent.send_signal(signal.SIGUSR1)
        idle.wait_for("done")
        idle.parent.wait(timeout=10)
        idle.wait_for_exit(time.monotonic())
        idle_memory = dict(ownerResident=owner[0], ownerFootprint=owner[1], vmResident=xpc[0], vmFootprint=xpc[1])
    finally:
        idle.cleanup()
    median = lambda key: statistics.median(t[key] for t in trials)
    result = dict(trials=trials, medianHelloMs=median("helloMs"), medianAnswerMs=median("answerMs"),
                  loadAverageAfter=os.getloadavg(), loadAverageBefore=load_before,
                  observedMaxResidentBytes=max(t["residentBytes"] for t in trials),
                  observedMaxFootprintBytes=max(t["footprintBytes"] for t in trials), idle=idle_memory,
                  checks={"Median first framed response within 1.5 s": median("answerMs") <= 1500})
    return result


RECEIVER_ID = "app.renkan.test.vmreceiver"
LSREGISTER = "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"


def build_receiver(work):
    app = work / "Receiver.app"
    (app / "Contents/MacOS").mkdir(parents=True)
    (app / "Contents/Info.plist").write_bytes(plistlib.dumps(dict(
        CFBundleExecutable="receiver", CFBundleIdentifier=RECEIVER_ID, CFBundlePackageType="APPL",
        CFBundleVersion="1", LSUIElement=True, NSPrincipalClass="NSApplication",
        CFBundleDocumentTypes=[dict(CFBundleTypeName="Probe", CFBundleTypeRole="Viewer",
                                    LSItemContentTypes=["public.data"])])))
    log = work / "received.log"
    ready = work / "ready"
    subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Wall", "-Werror", "-framework", "Cocoa", f'-DLOG_PATH="{log}"',
                    f'-DREADY_PATH="{ready}"', ROOT / "events/receiver.m", "-o", app / "Contents/MacOS/receiver"], check=True)
    subprocess.run(["xcrun", "clang", "-Wall", "-Werror", "-framework", "CoreServices", ROOT / "events/sender.c",
                    "-o", work / "sender"], check=True)
    sign(app, {})
    sign(work / "sender", {})
    return app, log, ready


def gate_events():
    """Gate 4: a host sender control and a fresh scan of the measured guest endpoints."""
    hashes = artifacts()
    _, scan, _ = complete(mode="scan", label="events")
    guest_scan = scan["answer"]
    work = BUILD / "events"
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    app, log, ready = build_receiver(work)
    receiver_binary = str(app / "Contents/MacOS/receiver")
    document = work / "document.probe"
    document.write_text("probe\n")
    receiver = subprocess.Popen([receiver_binary])
    try:
        deadline = time.monotonic() + 10
        while not ready.exists():
            if receiver.poll() is not None or time.monotonic() >= deadline:
                raise Inconclusive("Apple Events receiver did not start")
            time.sleep(0.05)
        sender = subprocess.run([work / "sender", RECEIVER_ID], capture_output=True, text=True)
        opener = subprocess.Popen(["open", "-g", "-a", app, document])
        opener.wait(timeout=10)
        deadline = time.monotonic() + 10
        while f"sender={opener.pid} " not in log.read_text() and time.monotonic() < deadline:
            time.sleep(0.05)
        received = log.read_text()
    finally:
        if receiver.poll() is None:
            receiver.terminate()
            try:
                receiver.wait(timeout=5)
            except subprocess.TimeoutExpired:
                receiver.kill()
                receiver.wait()
        subprocess.run([LSREGISTER, "-u", app], check=False)
        time.sleep(0.5)
        registered = subprocess.run([LSREGISTER, "-dump"], capture_output=True, text=True).stdout.count(str(app))
        shutil.rmtree(work)
    permission = int(re.search(r"permission (-?\d+)", sender.stdout)[1])
    checks = {
        "Receiver accepted an open-documents event from the host open process":
            f"'aevt' 'odoc' sender={opener.pid} " in received,
        "Guest has no network interface but loopback": guest_scan["net"] == "lo",
        "All three scanned ranges reset": scans_reset(guest_scan),
        "Scanned current owner, kernel and root": hashes == artifacts(),
        "Receiver registration removed": registered == 0,
    }
    result = dict(checks=checks, received=received.replace(str(work), "<work>"), openPid=opener.pid,
                  senderOutput=sender.stdout, guestScan=guest_scan, hashes=hashes,
                  customEventPreflight=dict(status=permission, sent=permission == 0,
                                            meaning="-1744 is errAEEventWouldRequireUserConsent; not sent"))
    return result


PACKAGE = BUILD / "package"
REPOSITORY = ROOT.parent.parent
BUNDLED = "Renkan.app/Contents/app/resources/vm"
HELPER = "Renkan.app/Contents/Helpers/renkan-vm-owner"
JVM_ENTITLEMENTS = {f"com.apple.security.cs.{key}": True for key in
                    ("allow-jit", "allow-unsigned-executable-memory", "disable-library-validation")}


def gradle_dmg(name, *extra):
    """Packages the real DMG with tools/gradle.sh, which takes a machine-wide slot, rerunning the app image tasks.

    Compose marks the jpackage task's app resources @Internal, so without --rerun a changed resource set
    would reuse the previous app image."""
    output = PACKAGE / "gradle" / name
    command = [REPOSITORY / "tools/gradle.sh", "--offline", "-Pkotlin.compiler.execution.strategy=in-process",
               "--init-script", ROOT / "package/probe-resources.gradle", f"-Prenkan.vmBuildRoot={output}",
               "--project-cache-dir", output / ".gradle", *extra,
               ":desktopApp:createDistributableImpl", "--rerun", ":desktopApp:packageDmg", "--rerun"]
    subprocess.run(command, check=True, cwd=REPOSITORY)
    return output / "desktopApp/compose/binaries/main/dmg/Renkan-1.0.0.dmg"


def attach(image, mountpoint):
    mountpoint.mkdir(parents=True, exist_ok=True)
    subprocess.run(["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", mountpoint, image], check=True,
                   stdout=subprocess.DEVNULL)


def detach(mountpoint):
    subprocess.run(["hdiutil", "detach", mountpoint], check=True, stdout=subprocess.DEVNULL)


def launch_copy(app):
    with tempfile.TemporaryDirectory(dir=PACKAGE) as home:
        database = Path(home) / "Library/Application Support/Renkan/library.db"
        env = dict(HOME=home, JAVA_TOOL_OPTIONS=f'-Duser.home="{home}"', PATH="/usr/bin:/bin")
        with open(PACKAGE / "startup.log", "wb") as log:
            process = subprocess.Popen([app / "Contents/MacOS/Renkan"], env=env, cwd=home, stdout=log, stderr=log)
            try:
                deadline = time.monotonic() + 30
                while process.poll() is None and time.monotonic() < deadline:
                    if database.exists() and database.stat().st_size > 0:
                        return True
                    time.sleep(0.05)
                return False
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
                        raise


def check_app(app, require_runtime=True):
    detail = signature(app)
    detail["entitlements"] = signed_entitlements(app)
    if require_runtime and (not detail["adhoc"] or not detail["runtime"] or detail["entitlements"] != JVM_ENTITLEMENTS):
        raise RuntimeError("unexpected Compose JVM signing configuration")
    return detail


def inspect_dmg(image, label):
    """Signature, mode and assets of the bundled owner, and whether a copy of the app boots a guest."""
    mount = PACKAGE / "mnt"
    installed = PACKAGE / f"installed-{label}"
    if installed.exists():
        shutil.rmtree(installed)
    attach(image, mount)
    try:
        owner = mount / HELPER if label == "resealed" else mount / BUNDLED / "renkan-vm-owner"
        seal = plistlib.loads((mount / "Renkan.app/Contents/_CodeSignature/CodeResources").read_bytes())
        nested = seal["files2"].get("Helpers/renkan-vm-owner", {})
        owner_signature = signature(owner)
        inside = dict(entitlements=signed_entitlements(owner), signature=owner_signature,
                      mode=oct(owner.stat().st_mode & 0o777),
                      app=check_app(mount / "Renkan.app", require_runtime=label == "resealed"),
                      nestedCode=nested.get("cdhash", b"").hex() == owner_signature["cdhash"]
                      and "requirement" in nested,
                      appVerify=subprocess.run(["codesign", "--verify", "--deep", "--strict", mount / "Renkan.app"],
                                               capture_output=True, text=True).returncode,
                      assets={name: fetch.sha256(mount / BUNDLED / name) for name in ["Image", "root.img"]})
        installed.mkdir()
        subprocess.run(["ditto", mount / "Renkan.app", installed / "Renkan.app"], check=True)
    finally:
        detach(mount)
    copied = installed / BUNDLED
    if label == "resealed":
        inside["appStarted"] = launch_copy(installed / "Renkan.app")
        run, answer, _ = complete(label=label, paths=dict(owner=installed / HELPER, kernel=copied / "Image",
                                                         root=copied / "root.img"))
        inside["boots"] = run.ended and answer["answer"]["source"] == 1
        inside["attribution"] = run.link
        shutil.rmtree(installed)
        return inside
    runs = BUILD / "runs"
    runs.mkdir(exist_ok=True)
    events = runs / f"installed-{label}.events"
    boot = subprocess.run([sys.executable, "-B", ROOT / "parent.py", "--owner", copied / "renkan-vm-owner",
                           "--kernel", copied / "Image", "--root", copied / "root.img", "--runs", runs,
                           "--events", events], capture_output=True, text=True, timeout=60)
    records = [json.loads(line) for line in boot.stdout.splitlines() if line.startswith("{")]
    answer = next((r for r in records if r["event"] == "answer"), None)
    inside["boots"] = bool(answer) and answer["answer"]["source"] == 1
    inside["bootError"] = next((r.get("error") for r in [json.loads(l) for l in events.read_text().splitlines()]
                                if r["event"] in ("invalid", "start-failed")), None) if events.exists() else boot.stderr[-300:]
    shutil.rmtree(installed)
    return inside


def reseal(image, target, entitlements):
    """Signs the bundled owner again with its entitlement after packaging, re-seals the app without --deep so
    nested signatures stay, and rebuilds a UDZO image of the same volume."""
    mount, staging = PACKAGE / "mnt", PACKAGE / "staging"
    if staging.exists():
        shutil.rmtree(staging)
    attach(image, mount)
    try:
        subprocess.run(["ditto", mount, staging], check=True)
    finally:
        detach(mount)
    shutil.rmtree(staging / ".fseventsd", ignore_errors=True)
    app = staging / "Renkan.app"
    owner = staging / HELPER
    owner.parent.mkdir(exist_ok=True)
    (staging / BUNDLED / owner.name).rename(owner)
    sign(owner, {VIRTUALIZATION: True}, OWNER_ID)
    sign(app, entitlements)
    target.unlink(missing_ok=True)
    subprocess.run(["hdiutil", "create", "-volname", "Renkan", "-srcfolder", staging, "-fs", "HFS+",
                    "-format", "UDZO", target], check=True, stdout=subprocess.DEVNULL)
    shutil.rmtree(staging)
    return target


def gate_package():
    """Gate 5: compare the release with the resealed image, start the app and boot its copied owner."""
    PACKAGE.mkdir(parents=True, exist_ok=True)
    resources = PACKAGE / "resources"
    if resources.exists():
        shutil.rmtree(resources)
    bundled = resources / "macos-arm64/vm"
    bundled.mkdir(parents=True)
    shutil.copy2(BIN / "owner", bundled / "renkan-vm-owner")
    for name in ["Image", "root.img"]:
        shutil.copy2(ASSETS / name, bundled / name)
    probe = gradle_dmg("probe", f"-Prenkan.vmProbeResources={resources}")
    mode_before_fix = (resources / "owner-mode-before-fix.txt").read_text()
    baseline = gradle_dmg("baseline")
    release = baseline.parent.parent / "app/Renkan.app"
    release_signature = check_app(release)
    if (release / "Contents/app/resources/vm").exists():
        raise RuntimeError("probe resources left in release")
    packaged = inspect_dmg(probe, "packaged")
    resealed = reseal(probe, PACKAGE / "resealed.dmg", release_signature["entitlements"])
    inside = inspect_dmg(resealed, "resealed")

    mount = PACKAGE / "mnt"
    quarantined = PACKAGE / "quarantined.dmg"
    shutil.copy2(resealed, quarantined)
    subprocess.run(["xattr", "-w", "com.apple.quarantine", f"0083;{int(time.time()):x};Safari;", quarantined], check=True)
    dmg_assess = subprocess.run(["spctl", "-a", "-t", "open", "--context", "context:primary-signature", "-v",
                                 quarantined], capture_output=True, text=True)
    attach(quarantined, mount)
    try:
        app_assess = subprocess.run(["spctl", "-a", "-t", "execute", "-v", mount / "Renkan.app"],
                                    capture_output=True, text=True)
        owner_assess = subprocess.run(["spctl", "-a", "-t", "execute", "-v", mount / HELPER],
                                      capture_output=True, text=True)
    finally:
        detach(mount)
    sizes = dict(baseline=baseline.stat().st_size, probe=probe.stat().st_size, resealed=resealed.stat().st_size)
    growth = (sizes["resealed"] - sizes["baseline"]) / (1 << 20)
    checks = {
        "Resealed: owner sealed as nested code under Helpers": inside["nestedCode"],
        "Resealed: copied app started with a temporary library": inside["appStarted"],
        "Resealed: app keeps Compose runtime and JVM entitlements": inside["app"]["runtime"]
            and inside["app"]["entitlements"] == JVM_ENTITLEMENTS,
        "Resealed: bundled owner keeps only the virtualization entitlement": inside["entitlements"] == {VIRTUALIZATION: True},
        "Resealed: bundled owner has the hardened runtime": inside["signature"]["runtime"],
        "Resealed: bundled owner is the binary the runner signed": inside["signature"]["cdhash"] == signature(BIN / "owner")["cdhash"],
        "Resealed: bundled owner is executable": inside["mode"] == "0o755",
        "Resealed: app passes a deep strict signature check": inside["appVerify"] == 0,
        "Resealed: bundled guest assets are the reproducible builds": inside["assets"] == {
            name: fetch.sha256(ASSETS / name) for name in ["Image", "root.img"]},
        "Resealed: owner copied out of the DMG boots a guest and answers": inside["boots"],
        "DMG growth at most 100 MiB": growth <= 100,
    }
    observations = {
        "Compose packageDmg keeps app runtime and JVM entitlements": packaged["app"]["runtime"]
            and packaged["app"]["entitlements"] == release_signature["entitlements"],
        "Compose packageDmg keeps the owner's entitlement": packaged["entitlements"] == {VIRTUALIZATION: True},
        "Compose packageDmg keeps the owner's hardened runtime": packaged["signature"]["runtime"],
        "Compose copies the owner with its executable bit": mode_before_fix == "rwxr-xr-x",
        "Owner from Compose's DMG boots a guest": packaged["boots"],
    }
    result = dict(checks=checks, observations=observations, sizes=sizes, growthMiB=round(growth, 2),
                  releaseImage=release_signature, composeResourceModeBeforeFix=mode_before_fix,
                  packaged=packaged, resealed=inside,
                  quarantine=dict(dmgAssessExit=dmg_assess.returncode, dmgAssess=dmg_assess.stderr.strip(),
                                  appAssessExit=app_assess.returncode, appAssess=app_assess.stderr.strip(),
                                  ownerAssessExit=owner_assess.returncode, ownerAssess=owner_assess.stderr.strip(),
                                  launched=False))
    result = json.loads(json.dumps(result).replace(str(PACKAGE), "<package>"))
    for path in [quarantined, resources, mount]:
        if path.is_dir():
            shutil.rmtree(path)
        elif path.exists():
            path.unlink()
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group()
    group.add_argument("--fetch", action="store_true", help="Download and verify the pinned inputs")
    group.add_argument("--toolchain", nargs="+", metavar="STEP", help="Run one guest/build.sh step in the build guest")
    group.add_argument("--build-only", action="store_true", help="Sign the owner and stage the guest builds; launch nothing")
    group.add_argument("--live", nargs="+", choices=["owner", "termination", "state", "events", "startup", "package"],
                       help="Boot guests and record the named gates")
    args = parser.parse_args()
    os.chdir(ROOT)
    if args.fetch:
        fetch.fetch()
    elif args.toolchain:
        build_job(args.toolchain[0], args.toolchain[1] if len(args.toolchain) > 1 else "1")
    elif args.build_only or args.live:
        data = record_build()
        sections = dict(owner="gate1", termination="gate2", state="gate3", events="gate4",
                        startup="gate6startup", package="gate5")
        for gate in args.live or []:
            save(data, sections[gate], dict(status="INCONCLUSIVE", reason="gate did not finish", checks={}))
            try:
                result = dict(owner=gate_owner, termination=gate_termination, state=gate_state,
                              events=gate_events, package=gate_package,
                              startup=gate_startup)[gate]()
            except Inconclusive as error:
                save(data, sections[gate], dict(status="INCONCLUSIVE", reason=str(error), checks={}))
                raise SystemExit(f"{gate}: INCONCLUSIVE: {error}")
            save(data, sections[gate], result)
            print(gate, json.dumps(result["checks"], indent=2))
            if not result["checks"] or not all(result["checks"].values()):
                raise SystemExit(f"{gate} failed")
    else:
        data = measurements()
        current = fingerprint(data) if "buildInputs" in data else None
        for section, value in sorted(data.items()):
            if isinstance(value, dict) and "checks" in value:
                if not current or value.get("fingerprint") != current:
                    print(section, "STALE")
                    continue
                if value.get("status") == "INCONCLUSIVE":
                    print(section, "INCONCLUSIVE", value["reason"])
                for name, passed in value["checks"].items():
                    print(f"{section}: {'PASS' if passed else 'FAIL'} {name}")

if __name__ == "__main__":
    main()
