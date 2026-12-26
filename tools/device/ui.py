#!/usr/bin/env -S python3 -u
"""Reads and drives an Android device's screen through adb, with waits that end.

    tools/device/ui.py labels                      every visible text and description, with its centre
    tools/device/ui.py tap TARGET                  tap the one element whose label matches TARGET, or x,y
    tools/device/ui.py has REGEX                   exit 0 when a label matches, 1 when none does
    tools/device/ui.py shot OUT.png                save a screenshot
    tools/device/ui.py wait-for REGEX [--fail-on REGEX] [--timeout SECONDS] [--watch-pid PID] [--interval SECONDS]

A label is an element's text or its description; an element with both has two labels.

wait-for exits 0 when a label matches REGEX, 1 when one matches --fail-on, 2 on timeout, 3 when the
process given by --watch-pid has exited, and 4 when no device is attached or it goes away. Every
command exits 4 without a device and 5 on an invalid argument, a missing adb, or more than one device
and none chosen. labels, tap and has also exit 5 when the screen could not be read; wait-for tries
again. Every adb call has its own timeout and no stdin, and ends by wait-for's deadline. Output is
unbuffered, so the tool works in the background.

The device is --serial, else ANDROID_SERIAL, else the only attached device.
"""

import argparse
import math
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


class SetupError(Exception):
    """An invalid argument, a missing adb or an ambiguous device; exits 5."""


class Parser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        self.exit(5, f"{self.prog}: error: {message}\n")


def regex(text):
    try:
        re.compile(text)
    except re.error as error:
        raise argparse.ArgumentTypeError(f"not a valid regular expression: {error}")
    return text


def seconds(text):
    value = float(text)
    if not math.isfinite(value) or value < 0:
        raise argparse.ArgumentTypeError(f"expected a finite number of seconds, 0 or more, got {text!r}")
    return value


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
    raise SetupError("No adb found. Set ANDROID_HOME to the Android SDK, or add sdk.dir to local.properties.")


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
    if not devices:
        raise DeviceGone("No device is attached.")
    if len(devices) > 1:
        raise SetupError("More than one device is attached; pass --serial or set ANDROID_SERIAL.")
    return devices[0]


def elements(serial, deadline=None):
    """Each labelled element on screen as (its distinct labels, x, y of its centre)."""
    # Removing the last dump first means a capture that writes nothing cannot pass off the old screen.
    # A failed capture shows up as a missing file below, so its own exit status is not checked.
    adb(["shell", f"rm -f {DUMP}; uiautomator dump {DUMP}"], serial, check=False, deadline=deadline)
    xml = adb(["exec-out", "cat", DUMP], serial, deadline=deadline)
    start = xml.find("<?xml")
    root = ET.fromstring(xml[start if start >= 0 else 0:])
    found = []
    for node in root.iter("node"):
        names = [name for name in dict.fromkeys((node.get("text"), node.get("content-desc"))) if name]
        match = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.get("bounds", ""))
        if names and match:
            left, top, right, bottom = map(int, match.groups())
            found.append((names, (left + right) // 2, (top + bottom) // 2))
    return found


def labels(serial, deadline=None):
    return [name for names, _, _ in elements(serial, deadline) for name in names]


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
    for names, x, y in elements(serial):
        for name in names:
            print(f"{x},{y}\t{name}")
    return 0


def cmd_tap(args, serial):
    point = re.fullmatch(r"(\d+),(\d+)", args.target)
    if point:
        x, y = point.groups()
    else:
        pattern = re.compile(args.target, re.IGNORECASE)
        matches = [item for item in elements(serial) if any(pattern.search(name) for name in item[0])]
        if len(matches) != 1:
            names = ", ".join(repr(" / ".join(names)) for names, _, _ in matches) or "none"
            print(f"Expected one element matching {args.target!r}, found {len(matches)}: {names}", file=sys.stderr)
            return 1
        _, x, y = matches[0]
    adb(["shell", "input", "tap", str(x), str(y)], serial)
    print(f"Tapped {x},{y}")
    return 0


def cmd_has(args, serial):
    pattern = re.compile(args.regex)
    return 0 if any(pattern.search(label) for label in labels(serial)) else 1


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
                current = labels(serial, deadline)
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
    parser = Parser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--serial", help="device serial; defaults to ANDROID_SERIAL or the only device")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("labels").set_defaults(func=cmd_labels)
    tap = sub.add_parser("tap")
    tap.add_argument("target", type=regex, help="a case-insensitive label regex, or x,y")
    tap.set_defaults(func=cmd_tap)
    has = sub.add_parser("has")
    has.add_argument("regex", type=regex)
    has.set_defaults(func=cmd_has)
    shot = sub.add_parser("shot")
    shot.add_argument("out")
    shot.set_defaults(func=cmd_shot)
    wait = sub.add_parser("wait-for")
    wait.add_argument("regex", type=regex)
    wait.add_argument("--fail-on", type=regex)
    wait.add_argument("--timeout", type=seconds, default=30)
    wait.add_argument("--watch-pid", type=int)
    wait.add_argument("--interval", type=seconds, default=1)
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
    except SetupError as error:
        print(error, file=sys.stderr)
        return 5
    except ET.ParseError as error:
        print(f"Could not read the screen: {error}", file=sys.stderr)
        return 5


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
