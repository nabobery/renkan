#!/usr/bin/env python3
"""Build and measure the Linux guest prototype. Without a mode it prints the recorded results."""
import argparse
import ctypes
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
GUEST_FILES = ["build.sh", "buildenv-packages", "kernel.fragment", "kernel.config", "init.c", "vscan.c", "Probe.java"]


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
        if source.exists():
            shutil.copy2(source, inputs / name)
    (SHARE / "apk-cache").mkdir(exist_ok=True)
    OUT.mkdir(exist_ok=True)


def build_job(step, run, cpus=8, memory_mib=6144, timeout=3600):
    """Boots the build guest once for one step of guest/build.sh and returns its console log."""
    paths = fetch.fetch()
    images.build_environment(paths, BUILD / "env")
    launcher = builder()
    prepare_share(paths)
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
    print(f"{step} {run} took {time.monotonic() - started:.1f} s")
    return text


def build_owner():
    """Compiles and signs the owner with only the virtualization entitlement, and checks the signature."""
    detail = swift(ROOT / "owner/Owner.swift", BIN / "owner", {VIRTUALIZATION: True}, OWNER_ID)
    print("owner", detail["cdhash"], signed_entitlements(BIN / "owner"))
    return detail


def stage_assets():
    """Copies the first of each pair of reproducible guest builds into the assets the owner boots."""
    pairs = {"Image": ("Image.1", "Image.2"), "root.img": ("root.1.img", "root.2.img")}
    digests = {}
    ASSETS.mkdir(parents=True, exist_ok=True)
    for name, (first, second) in pairs.items():
        a, b = fetch.sha256(OUT / first), fetch.sha256(OUT / second) if (OUT / second).exists() else None
        digests[name] = dict(first=a, second=b, identical=a == b, bytes=(OUT / first).stat().st_size)
        (ASSETS / name).unlink(missing_ok=True)
        shutil.copy2(OUT / first, ASSETS / name)
        os.chmod(ASSETS / name, 0o444)
    print(json.dumps(digests, indent=2))
    return digests


XPC = "com.apple.Virtualization.VirtualMachine"
_libproc = ctypes.CDLL("/usr/lib/libproc.dylib")


def pid_path(pid):
    """The executable of a live PID, or None once it is gone."""
    buffer = ctypes.create_string_buffer(4096)
    size = _libproc.proc_pidpath(int(pid), buffer, ctypes.c_uint32(len(buffer)))
    return buffer.value.decode() if size > 0 else None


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


def all_pids():
    count = _libproc.proc_listallpids(None, 0)
    buffer = (ctypes.c_int * (count + 256))()
    count = _libproc.proc_listallpids(buffer, ctypes.sizeof(buffer))
    return list(buffer[:count])


def parent_pid(pid):
    """The parent PID from proc_pidinfo(PROC_PIDTBSDINFO), or None once the PID is gone."""
    info = (ctypes.c_uint32 * 64)()
    if _libproc.proc_pidinfo(int(pid), 3, ctypes.c_uint64(0), info, ctypes.sizeof(info)) <= 0:
        return None
    return info[4]


def xpc_processes():
    found = {}
    for pid in all_pids():
        path = pid_path(pid)
        if path and path.endswith("/" + XPC):
            found[pid] = parent_pid(pid)
    return found


def owner_paths():
    return dict(owner=BIN / "owner", kernel=ASSETS / "Image", root=ASSETS / "root.img")


class Run:
    """One parent.py process and the owner and VM process it started, watched from outside."""

    def __init__(self, mode="hello", marker="", block=False, console=None, label="run"):
        paths = owner_paths()
        self.before = set(xpc_processes())
        runs = BUILD / "runs"
        runs.mkdir(exist_ok=True)
        self.events_path = runs / f"{label}-{time.time_ns()}.events"
        command = [sys.executable, "-B", str(ROOT / "parent.py"), "--owner", str(paths["owner"]),
                   "--kernel", str(paths["kernel"]), "--root", str(paths["root"]), "--runs", str(runs),
                   "--events", str(self.events_path), "--mode", mode, "--marker", marker]
        if block:
            command.append("--block")
        if console:
            command += ["--console", str(console)]
        self.parent = subprocess.Popen(command, stdout=subprocess.PIPE, text=True)
        self.lines = queue.Queue()
        self.records = []
        threading.Thread(target=self._read, daemon=True).start()
        self.owner = self.xpc = self.scratch = None
        self.samples = []
        self.new_vms = {}
        self.watching = threading.Event()
        threading.Thread(target=self._watch_vms, daemon=True).start()

    def _watch_vms(self):
        deadline = time.monotonic() + 30
        while not self.watching.is_set() and time.monotonic() < deadline:
            for pid, ppid in xpc_processes().items():
                if pid not in self.before and pid not in self.new_vms:
                    self.new_vms[pid] = (ppid, pid_path(pid))
            if self.new_vms:
                return
            time.sleep(0.001)

    def _read(self):
        for line in self.parent.stdout:
            self.lines.put(json.loads(line))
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
                self.owner, self.scratch = record["owner"], Path(record["scratch"])
            if record["event"] == event:
                return record
        raise TimeoutError(f"no {event} within {timeout} s: {self.records} {self.events()}")

    def find_vm(self, timeout=10):
        deadline = time.monotonic() + timeout
        while not self.new_vms and time.monotonic() < deadline:
            time.sleep(0.001)
        self.watching.set()
        time.sleep(0.01)
        late = {pid for pid in xpc_processes() if pid not in self.before and pid not in self.new_vms}
        if len(self.new_vms) != 1 or late:
            raise RuntimeError(f"expected one new VM process, found {self.new_vms} and {late}")
        (self.xpc, (ppid, self.xpc_path)), = self.new_vms.items()
        self.owner_path = str(BIN / "owner")
        return ppid

    def sample(self):
        owner, xpc = usage(self.owner) if self.owner else None, usage(self.xpc) if self.xpc else None
        self.samples.append((time.time() * 1000, owner, xpc))
        return owner, xpc

    def events(self):
        try:
            return [json.loads(line) for line in self.events_path.read_text().splitlines() if line.startswith("{")]
        except FileNotFoundError:
            return []

    def gone(self):
        owner = self.owner is None or pid_path(self.owner) != self.owner_path
        xpc = self.xpc is None or pid_path(self.xpc) != self.xpc_path
        return owner, xpc

    def cleanup(self):
        if self.parent.poll() is None:
            self.parent.kill()
            self.parent.wait()
        for pid, path in [(self.owner, getattr(self, "owner_path", None)), (self.xpc, getattr(self, "xpc_path", None))]:
            if pid and path and pid_path(pid) == path:
                os.kill(pid, signal.SIGKILL)
        if self.scratch and self.scratch.exists():
            shutil.rmtree(self.scratch)


def sampler(run, stop, every=0.005):
    while not stop.is_set():
        run.sample()
        time.sleep(every)


def complete(**settings):
    """Runs one source to its answer and end, sampling memory, and returns the run and the parent's records."""
    run = Run(**settings)
    stop = threading.Event()
    try:
        run.wait_for("hello")
        run.vm_parent = run.find_vm()
        threading.Thread(target=sampler, args=(run, stop), daemon=True).start()
        answer = run.wait_for("answer")
        done = run.wait_for("done")
        stop.set()
        run.parent.wait(timeout=10)
        deadline = time.monotonic() + 5
        while not all(run.gone()) and time.monotonic() < deadline:
            time.sleep(0.001)
        run.ended = all(run.gone())
        return run, answer, done
    finally:
        stop.set()
        run.cleanup()


def peak(samples):
    resident = max((sum(u[0] for u in pair if u) for _, *pair in samples), default=0)
    footprint = max((sum(u[1] for u in pair if u) for _, *pair in samples), default=0)
    return dict(residentBytes=resident, footprintBytes=footprint, samples=len(samples))


def event(run, name):
    return [record for record in run.events() if record["event"] == name]


def save(section, value):
    data = json.loads(MEASUREMENT.read_text()) if MEASUREMENT.exists() else {}
    data[section] = value
    MEASUREMENT.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")


def host():
    product = subprocess.check_output(["sw_vers", "-productVersion"], text=True).strip()
    build = subprocess.check_output(["sw_vers", "-buildVersion"], text=True).strip()
    xcode = subprocess.check_output(["xcodebuild", "-version"], text=True).splitlines()[0]
    return f"macOS {product} ({build}), {os.uname().machine}, {xcode}"


def gate_owner():
    """Gate 1: one owner, one VM, the listed devices only, one vsock stream and one framed answer."""
    root_before = fetch.sha256(ASSETS / "root.img")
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
        "Owner configured no network, sharing, console, serial, entropy, balloon, graphics, input, audio or USB":
            all(configured[k] == 0 for k in ["network", "sharing", "consoles", "serial", "entropy", "balloon",
                                             "graphics", "keyboards", "pointing", "audio", "usb"]),
        "Owner configured two disks and one socket device": configured["storage"] == 2 and configured["sockets"] == 1,
        "Guest sees two block devices and one vsock device only": devices == ["0x0002", "0x0002", "0x0013"],
        "Guest has no network interface but loopback": answer["net"] == "lo",
        "Guest root is read-only squashfs": "/dev/root / squashfs ro," in answer["mounts"],
        "Every host vsock port refused the guest": "open 0" in answer["host"] and "count 65535" in answer["host"],
        "Owner refused the second connection": len(event(scan, "refused")) >= 1,
        "Root image unchanged": fetch.sha256(ASSETS / "root.img") == root_before,
        "Owner and VM gone after each run": hello.ended and scan.ended,
    }
    result = dict(checks=checks, ownerCDHash=detail["cdhash"], configured=configured, guest=answer,
                  ownerEvents=hello.events(), memory=peak(hello.samples))
    save("gate1", result)
    return result


def gate_termination(repeats=5):
    """Gate 2: a detached grandchild and a blocked call, then each way the run can end, watched from outside."""
    cases = {}
    for case in ["cancellation", "parentKilled", "ownerKilled"]:
        trials = []
        for _ in range(repeats):
            run = Run(mode="spawn", block=True, label=case)
            try:
                run.wait_for("hello")
                run.find_vm()
                answer = run.wait_for("answer")["answer"]
                run.wait_for("blocked")
                time.sleep(0.5)
                if not all(path for path in [pid_path(run.owner), pid_path(run.xpc)]):
                    raise RuntimeError("owner or VM missing before the trigger")
                start = time.time() * 1000
                if case == "cancellation":
                    os.kill(run.parent.pid, signal.SIGUSR1)
                elif case == "parentKilled":
                    os.kill(run.parent.pid, signal.SIGKILL)
                else:
                    os.kill(run.owner, signal.SIGKILL)
                owner_ms = xpc_ms = None
                while time.time() * 1000 - start < 10_000 and (owner_ms is None or xpc_ms is None):
                    owner_gone, xpc_gone = run.gone()
                    elapsed = time.time() * 1000 - start
                    if owner_gone and owner_ms is None:
                        owner_ms = elapsed
                    if xpc_gone and xpc_ms is None:
                        xpc_ms = elapsed
                    time.sleep(0.0005)
                run.parent.wait(timeout=10)
                run.drain()
                time.sleep(0.2)
                leftovers = [pid for pid, _, path in processes() if path in (str(BIN / "owner"),)]
                finish = event(run, "finish")
                trials.append(dict(
                    grandchild=answer["grandchild"], grandchildParent=answer["grandchildParent"],
                    grandchildSession=answer["grandchildSession"], ownerGoneMs=owner_ms, vmGoneMs=xpc_ms,
                    ownerReason=finish[0]["reason"] if finish else None,
                    ownerStopped=bool(event(run, "stopped")),
                    parentSawEnd=[r["event"] + (" " + r["error"] if "error" in r else "")
                                  for r in run.records if r["event"] in ("eof", "done", "cancelled")],
                    leftoverOwners=leftovers, newVMs=sorted(set(xpc_processes()) - run.before),
                    scratchLeftByParent=bool(run.scratch and run.scratch.exists()),
                ))
            finally:
                run.cleanup()
        cases[case] = trials
    checks = {}
    for case, trials in cases.items():
        checks[f"Grandchild detached before {case}"] = all(
            t["grandchildParent"] == "1" and t["grandchildSession"] == str(t["grandchild"]) for t in trials)
        checks[f"Owner and VM gone within 5 s after {case}"] = all(
            t["ownerGoneMs"] is not None and t["vmGoneMs"] is not None and max(t["ownerGoneMs"], t["vmGoneMs"]) < 5000
            for t in trials)
        checks[f"No owner or VM left after {case}"] = all(not t["leftoverOwners"] and not t["newVMs"] for t in trials)
    result = dict(checks=checks, cases=cases)
    save("gate2", result)
    return result


def differing_properties(first, second):
    """Device tree paths whose size or digest differ between two "path size digest" listings."""
    a, b = ({line.rsplit(" ", 2)[0]: line for line in tree.splitlines()} for tree in (first, second))
    return sorted(key for key in a.keys() | b.keys() if a.get(key) != b.get(key))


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
        "A saw its own marker (control)": control["scratchHasMarker"] and control["kernelLogHasMarker"]
            and control["hostname"] == marker and "/tmp/marker" in control["tmpEntries"],
        "A could not write the root file system or device": "Read-only" in written["rootFile"]
            and written["rootDevice"] != "ok",
        "B found no tmp entries": found["tmpEntries"] == "[]",
        "B scratch is all zeros": found["scratchNonZeroBytes"] == 0 and not found["scratchHasMarker"],
        "B root has no marker": not found["rootHasMarker"],
        "B hostname and domain name are the defaults": found["hostname"] == "guest" and found["domainname"] == "(none)",
        "B kernel log has no marker": not found["kernelLogHasMarker"],
        "Boot IDs differ": written["bootId"] != found["bootId"],
        "Machine identifiers differ": machines[0] != machines[1],
        "Only the KASLR seed differs in the device tree": differing == ["/chosen/kaslr-seed"],
        "No host vsock port answered after A": "open 0" in c_answer["answer"]["host"],
        "Root image unchanged": fetch.sha256(ASSETS / "root.img") == root_before,
        "Scratch directories of A and B removed": not a.scratch.exists() and not b.scratch.exists(),
    }
    result = dict(checks=checks, marker=marker, sourceA=written, control=control, sourceB=found,
                  deviceTreeDiff=differing, machineIdentifiers=machines)
    save("gate3", result)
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
                           connectedMs=owner["connected"] - launched["launched"], **peak(run.samples)))
    idle = Run(mode="hello", block=True, label="idle")
    try:
        idle.wait_for("hello")
        idle.find_vm()
        idle.wait_for("blocked")
        time.sleep(3)
        owner, xpc = idle.sample()
        idle_memory = dict(ownerResident=owner[0], ownerFootprint=owner[1], vmResident=xpc[0], vmFootprint=xpc[1])
    finally:
        idle.cleanup()
    median = lambda key: statistics.median(t[key] for t in trials)
    result = dict(trials=trials, medianHelloMs=median("helloMs"), medianAnswerMs=median("answerMs"),
                  loadAverageAfter=os.getloadavg(), loadAverageBefore=load_before,
                  peakResidentBytes=max(t["residentBytes"] for t in trials),
                  peakFootprintBytes=max(t["footprintBytes"] for t in trials), idle=idle_memory,
                  checks={"Median first framed response within 1.5 s": median("answerMs") <= 1500})
    save("gate6startup", result)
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
    subprocess.run(["xcrun", "clang", "-fobjc-arc", "-Wall", "-Werror", "-framework", "Cocoa", f'-DLOG_PATH="{log}"',
                    ROOT / "events/receiver.m", "-o", app / "Contents/MacOS/receiver"], check=True)
    subprocess.run(["xcrun", "clang", "-Wall", "-Werror", "-framework", "CoreServices", ROOT / "events/sender.c",
                    "-o", work / "sender"], check=True)
    sign(app, {})
    sign(work / "sender", {})
    return app, log


def gate_events(guest_scan):
    """Gate 4: an ordinary host process gets an Apple Event accepted; the guest has no path to any host service."""
    work = BUILD / "events"
    if work.exists():
        shutil.rmtree(work)
    work.mkdir(parents=True)
    app, log = build_receiver(work)
    receiver_binary = str(app / "Contents/MacOS/receiver")
    document = work / "document.probe"
    document.write_text("probe\n")
    try:
        subprocess.run(["open", "-g", app], check=True)
        deadline = time.monotonic() + 10
        while not any(path == receiver_binary for _, _, path in processes()) and time.monotonic() < deadline:
            time.sleep(0.05)
        sender = subprocess.run([work / "sender", RECEIVER_ID], capture_output=True, text=True)
        opener = subprocess.Popen(["open", "-g", "-a", app, document])
        opener.wait(timeout=10)
        deadline = time.monotonic() + 10
        while not log.exists() and time.monotonic() < deadline:
            time.sleep(0.05)
        received = log.read_text() if log.exists() else ""
    finally:
        for pid, _, path in processes():
            if path == receiver_binary:
                os.kill(pid, signal.SIGTERM)
        subprocess.run([LSREGISTER, "-u", app], check=False)
        time.sleep(0.5)
        registered = subprocess.run([LSREGISTER, "-dump"], capture_output=True, text=True).stdout.count(str(app))
        shutil.rmtree(work)
    permission = int(re.search(r"permission (-?\d+)", sender.stdout)[1])
    checks = {
        "Receiver accepted an open-documents event from the host open process":
            f"'aevt' 'odoc' sender={opener.pid} " in received,
        "Guest has no network interface but loopback": guest_scan["net"] == "lo",
        "Guest reached no host vsock port": "open 0" in guest_scan["host"],
        "Receiver registration removed": registered == 0,
    }
    result = dict(checks=checks, received=received.replace(str(work), "<work>"), openPid=opener.pid,
                  senderOutput=sender.stdout, guestScan=guest_scan["host"],
                  customEventPreflight=dict(status=permission, sent=permission == 0,
                                            meaning="-1744 is errAEEventWouldRequireUserConsent; not sent"))
    save("gate4", result)
    return result


PACKAGE = BUILD / "package"
REPOSITORY = ROOT.parent.parent
DMG = REPOSITORY / "desktopApp/build/compose/binaries/main/dmg/Renkan-1.0.0.dmg"
BUNDLED = "Renkan.app/Contents/app/resources/vm"


def gradle_dmg(name, *extra):
    """Packages the real DMG with tools/gradle.sh, which takes a machine-wide slot, rerunning the app image tasks.

    Compose marks the jpackage task's app resources @Internal, so without --rerun a changed resource set
    would reuse the previous app image."""
    command = [REPOSITORY / "tools/gradle.sh", "--offline", "-Pkotlin.compiler.execution.strategy=in-process", *extra,
               ":desktopApp:createDistributableImpl", "--rerun", ":desktopApp:packageDmg", "--rerun"]
    subprocess.run(command, check=True, cwd=REPOSITORY)
    target = PACKAGE / f"{name}.dmg"
    shutil.copy2(DMG, target)
    return target


def attach(image, mountpoint):
    mountpoint.mkdir(parents=True, exist_ok=True)
    subprocess.run(["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", mountpoint, image], check=True,
                   stdout=subprocess.DEVNULL)


def detach(mountpoint):
    subprocess.run(["hdiutil", "detach", mountpoint], check=False, stdout=subprocess.DEVNULL)


def inspect_dmg(image, label):
    """Signature, mode and assets of the bundled owner, and whether a copy of the app boots a guest."""
    mount = PACKAGE / "mnt"
    installed = PACKAGE / f"installed-{label}"
    if installed.exists():
        shutil.rmtree(installed)
    attach(image, mount)
    try:
        owner = mount / BUNDLED / "renkan-vm-owner"
        inside = dict(entitlements=signed_entitlements(owner), signature=signature(owner),
                      mode=oct(owner.stat().st_mode & 0o777), app=signature(mount / "Renkan.app"),
                      appVerify=subprocess.run(["codesign", "--verify", "--deep", "--strict", mount / "Renkan.app"],
                                               capture_output=True, text=True).returncode,
                      assets={name: fetch.sha256(mount / BUNDLED / name) for name in ["Image", "root.img"]})
        installed.mkdir()
        subprocess.run(["ditto", mount / "Renkan.app", installed / "Renkan.app"], check=True)
    finally:
        detach(mount)
    copied = installed / BUNDLED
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


def reseal(image, target):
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
    sign(app / "Contents/app/resources/vm/renkan-vm-owner", {VIRTUALIZATION: True}, OWNER_ID)
    subprocess.run(["codesign", "--force", "--sign", "-", app], check=True, capture_output=True)
    target.unlink(missing_ok=True)
    subprocess.run(["hdiutil", "create", "-volname", "Renkan", "-srcfolder", staging, "-fs", "HFS+",
                    "-format", "UDZO", target], check=True, stdout=subprocess.DEVNULL)
    shutil.rmtree(staging)
    return target


def gate_package():
    """Gate 5 and the size budget: the real packageDmg with the probe resources, then a guest from a copied app."""
    PACKAGE.mkdir(parents=True, exist_ok=True)
    resources = PACKAGE / "resources"
    if resources.exists():
        shutil.rmtree(resources)
    bundled = resources / "macos-arm64/vm"
    bundled.mkdir(parents=True)
    shutil.copy2(BIN / "owner", bundled / "renkan-vm-owner")
    for name in ["Image", "root.img"]:
        shutil.copy2(ASSETS / name, bundled / name)
    probe = gradle_dmg("probe", "--init-script", ROOT / "package/probe-resources.gradle",
                       f"-Prenkan.vmProbeResources={resources}")
    mode_before_fix = (resources / "owner-mode-before-fix.txt").read_text()
    baseline = gradle_dmg("baseline")
    packaged = inspect_dmg(probe, "packaged")
    resealed = reseal(probe, PACKAGE / "resealed.dmg")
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
        owner_assess = subprocess.run(["spctl", "-a", "-t", "execute", "-v", mount / BUNDLED / "renkan-vm-owner"],
                                      capture_output=True, text=True)
    finally:
        detach(mount)
    sizes = dict(baseline=baseline.stat().st_size, probe=probe.stat().st_size, resealed=resealed.stat().st_size)
    growth = (sizes["probe"] - sizes["baseline"]) / (1 << 20)
    checks = {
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
        "Compose packageDmg keeps the owner's entitlement": packaged["entitlements"] == {VIRTUALIZATION: True},
        "Compose packageDmg keeps the owner's hardened runtime": packaged["signature"]["runtime"],
        "Compose copies the owner with its executable bit": mode_before_fix == "rwxr-xr-x",
        "Owner from Compose's DMG boots a guest": packaged["boots"],
    }
    result = dict(checks=checks, observations=observations, sizes=sizes, growthMiB=round(growth, 2),
                  composeResourceModeBeforeFix=mode_before_fix, packaged=packaged, resealed=inside,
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
    save("gate5", result)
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
        save("host", host())
        save("owner", build_owner())
        save("guestBuilds", stage_assets())
        for gate in args.live or []:
            if gate == "owner":
                result = gate_owner()
            elif gate == "termination":
                result = gate_termination()
            elif gate == "state":
                result = gate_state()
            elif gate == "events":
                scan = json.loads(MEASUREMENT.read_text())["gate1"]["guest"]
                result = gate_events(scan)
            elif gate == "package":
                result = gate_package()
            else:
                result = gate_startup()
            print(gate, json.dumps(result["checks"], indent=2))
    else:
        data = json.loads(MEASUREMENT.read_text()) if MEASUREMENT.exists() else {}
        for section, value in sorted(data.items()):
            if isinstance(value, dict) and "checks" in value:
                for name, passed in value["checks"].items():
                    print(f"{section}: {'PASS' if passed else 'FAIL'} {name}")

if __name__ == "__main__":
    main()
