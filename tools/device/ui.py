#!/usr/bin/env -S python3 -u
"""Reads and drives an Android device's screen through adb, with waits that end.

    tools/device/ui.py labels                      every visible text and description, with its centre
    tools/device/ui.py tap TARGET                  tap the one element whose label matches TARGET, or x,y
    tools/device/ui.py has REGEX                   exit 0 when a label matches, 1 when none does
    tools/device/ui.py shot OUT.png                save a screenshot
    tools/device/ui.py wait-for REGEX [--fail-on REGEX] [--timeout SECONDS] [--watch-pid PID] [--interval SECONDS]

wait-for exits 0 when a label matches REGEX, 1 when one matches --fail-on, 2 on timeout, 3 when the
process given by --watch-pid has exited, and 4 when the device goes away. Every adb call has its own
timeout and no stdin, and ends by wait-for's deadline. Output is unbuffered, so the tool works in the
background.

The device is --serial, else ANDROID_SERIAL, else the only attached device.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

ADB_TIMEOUT = 30
DUMP = "/sdcard/renkan-ui.xml"


class DeviceGone(Exception):
    pass


class DeadlinePassed(Exception):
    pass


def sdk_dirs():
    if os.environ.get("ANDROID_HOME"):
        yield os.environ["ANDROID_HOME"]
    root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    try:
        with open(os.path.join(root, "local.properties")) as handle:
            for line in handle:
                if line.startswith("sdk.dir="):
                    yield line[len("sdk.dir="):].strip()
    except OSError:
        pass
    yield os.path.expanduser("~/Library/Android/sdk")
    yield os.path.expanduser("~/Android/Sdk")


def adb_path():
    for sdk in sdk_dirs():
        candidate = os.path.join(sdk, "platform-tools", "adb")
        if os.access(candidate, os.X_OK):
            return candidate
    found = shutil.which("adb")
    if found:
        return found
    sys.exit("No adb found. Set ANDROID_HOME to the Android SDK, or add sdk.dir to local.properties.")


def adb(args, serial=None, check=True, binary=False, deadline=None):
    command = [adb_path()] + (["-s", serial] if serial else []) + args
    timeout = ADB_TIMEOUT
    if deadline is not None:
        timeout = min(timeout, deadline - time.monotonic())
        if timeout <= 0:
            raise DeadlinePassed()
    try:
        result = subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True,
                                timeout=timeout, text=not binary)
    except subprocess.TimeoutExpired:
        if deadline is not None and time.monotonic() >= deadline:
            raise DeadlinePassed()
        raise DeviceGone(f"adb {' '.join(args)} did not answer in {ADB_TIMEOUT}s")
    if check and result.returncode != 0:
        raise DeviceGone(f"adb {' '.join(args)} failed: {(result.stderr or '').strip()}")
    return result.stdout


def pick_serial(requested, deadline=None):
    if requested:
        return requested
    if os.environ.get("ANDROID_SERIAL"):
        return os.environ["ANDROID_SERIAL"]
    lines = adb(["devices"], deadline=deadline).splitlines()[1:]
    devices = [line.split()[0] for line in lines if line.strip().endswith("device")]
    if len(devices) != 1:
        sys.exit("No device is attached." if not devices
                 else "More than one device is attached; pass --serial or set ANDROID_SERIAL.")
    return devices[0]


def labels(serial, deadline=None):
    adb(["shell", "uiautomator", "dump", DUMP], serial, deadline=deadline)
    xml = adb(["exec-out", "cat", DUMP], serial, deadline=deadline)
    start = xml.find("<?xml")
    root = ET.fromstring(xml[start if start >= 0 else 0:])
    found = []
    for node in root.iter("node"):
        label = node.get("text") or node.get("content-desc") or ""
        match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if label and match:
            left, top, right, bottom = map(int, match.groups())
            found.append((label, (left + right) // 2, (top + bottom) // 2))
    return found


def alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    # An exited process its parent has not reaped yet still answers kill 0; it is a zombie.
    try:
        state = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], stdin=subprocess.DEVNULL,
                               capture_output=True, text=True, timeout=10).stdout.strip()
    except (OSError, subprocess.TimeoutExpired):
        return True
    return bool(state) and not state.startswith("Z")


def present(serial, deadline=None):
    try:
        return adb(["get-state"], serial, check=False, deadline=deadline).strip() == "device"
    except DeviceGone:
        return False


def cmd_labels(args, serial):
    for label, x, y in labels(serial):
        print(f"{x},{y}\t{label}")
    return 0


def cmd_tap(args, serial):
    point = re.fullmatch(r"(\d+),(\d+)", args.target)
    if point:
        x, y = point.groups()
    else:
        pattern = re.compile(args.target, re.IGNORECASE)
        matches = [item for item in labels(serial) if pattern.search(item[0])]
        if len(matches) != 1:
            names = ", ".join(repr(label) for label, _, _ in matches) or "none"
            print(f"Expected one element matching {args.target!r}, found {len(matches)}: {names}", file=sys.stderr)
            return 1
        _, x, y = matches[0]
    adb(["shell", "input", "tap", str(x), str(y)], serial)
    print(f"Tapped {x},{y}")
    return 0


def cmd_has(args, serial):
    pattern = re.compile(args.regex)
    return 0 if any(pattern.search(label) for label, _, _ in labels(serial)) else 1


def cmd_shot(args, serial):
    data = adb(["exec-out", "screencap", "-p"], serial, binary=True)
    with open(args.out, "wb") as handle:
        handle.write(data)
    print(f"Saved {args.out}")
    return 0


def cmd_wait_for(args, serial):
    want = re.compile(args.regex)
    fail = re.compile(args.fail_on) if args.fail_on else None
    deadline = args.deadline
    while True:
        if args.watch_pid and not alive(args.watch_pid):
            print(f"Process {args.watch_pid} exited before {args.regex!r} appeared.", file=sys.stderr)
            return 3
        try:
            if not present(serial, deadline):
                print(f"Device {serial} went away.", file=sys.stderr)
                return 4
            try:
                current = [label for label, _, _ in labels(serial, deadline)]
            except (DeviceGone, ET.ParseError):
                current = []
        except DeadlinePassed:
            current = []
        if time.monotonic() >= deadline:
            current = []
        if fail:
            failed = [label for label in current if fail.search(label)]
            if failed:
                print(f"Failure label appeared: {failed[0]!r}", file=sys.stderr)
                return 1
        matched = [label for label in current if want.search(label)]
        if matched:
            print(f"Found {matched[0]!r}")
            return 0
        if time.monotonic() >= deadline:
            print(f"Timed out after {args.timeout}s waiting for {args.regex!r}.", file=sys.stderr)
            return 2
        time.sleep(min(args.interval, max(deadline - time.monotonic(), 0)))


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--serial", help="device serial; defaults to ANDROID_SERIAL or the only device")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("labels").set_defaults(func=cmd_labels)
    tap = sub.add_parser("tap")
    tap.add_argument("target", help="a case-insensitive label regex, or x,y")
    tap.set_defaults(func=cmd_tap)
    has = sub.add_parser("has")
    has.add_argument("regex")
    has.set_defaults(func=cmd_has)
    shot = sub.add_parser("shot")
    shot.add_argument("out")
    shot.set_defaults(func=cmd_shot)
    wait = sub.add_parser("wait-for")
    wait.add_argument("regex")
    wait.add_argument("--fail-on")
    wait.add_argument("--timeout", type=float, default=30)
    wait.add_argument("--watch-pid", type=int)
    wait.add_argument("--interval", type=float, default=1)
    wait.set_defaults(func=cmd_wait_for)
    args = parser.parse_args(argv)
    args.deadline = time.monotonic() + args.timeout if args.command == "wait-for" else None
    try:
        return args.func(args, pick_serial(args.serial, args.deadline))
    except DeadlinePassed:
        print(f"Timed out after {args.timeout}s looking for the device.", file=sys.stderr)
        return 2
    except DeviceGone as error:
        print(error, file=sys.stderr)
        return 4


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
