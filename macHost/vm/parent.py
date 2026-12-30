#!/usr/bin/env python3
"""The Renkan-side parent of one source run: starts the owner, speaks ADR 0043's frames, then ends it.

It prints one JSON line per milestone on standard output. With --block it sends a call the guest never
answers, prints "blocked" and waits; SIGUSR1 then cancels the run the way the supervisor ends a helper
unasked: cancel the call, close the connection, terminate the owner and wait for its exit.
"""
import argparse
import json
from pathlib import Path
import shutil
import signal
import struct
import subprocess
import tempfile
import threading
import time

VERSION = 1
HELLO, OPEN, CALL, CANCEL, ANSWER, ANSWER_END, CREDIT, CLOSE = 1, 2, 3, 4, 5, 6, 7, 13
HEADER = struct.Struct(">BBii")
MAX_DATA = 64 * 1024
MAX_REQUEST = 256 * 1024
TO_PARENT = {HELLO: (0, 0, 0, 0), ANSWER: (0, None, 1, MAX_DATA), ANSWER_END: (0, None, 0, 0)}


class ProtocolError(Exception):
    pass


def frame(kind, ident, payload=b""):
    return HEADER.pack(VERSION, kind, ident, len(payload)) + payload


def text(value):
    data = value.encode()
    return struct.pack(">i", len(data)) + data


def open_payload(source, settings):
    return struct.pack(">qi", source, len(settings)) + b"".join(text(k) + text(v) for k, v in settings.items())


def call_payload(kind, argument):
    return bytes([kind]) + argument.encode()


def read_exact(stream, size):
    data = b""
    while len(data) < size:
        chunk = stream.read(size - len(data))
        if not chunk:
            raise EOFError
        data += chunk
    return data


def read_frame(stream):
    """The next frame for the parent, checked before its payload is read. None when the stream ends between frames."""
    first = stream.read(1)
    if not first:
        return None
    version, kind, ident, length = HEADER.unpack(first + read_exact(stream, HEADER.size - 1))
    if version != VERSION:
        raise ProtocolError(f"version {version}")
    if kind not in TO_PARENT:
        raise ProtocolError(f"type {kind} is not for the parent")
    low, high, shortest, longest = TO_PARENT[kind]
    if ident < low or (high is not None and ident > high):
        raise ProtocolError(f"type {kind} cannot have ID {ident}")
    if not shortest <= length <= longest:
        raise ProtocolError(f"type {kind} cannot carry {length} bytes")
    return kind, ident, read_exact(stream, length)


def say(**record):
    record["ms"] = time.time() * 1000
    print(json.dumps(record, sort_keys=True), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--owner", required=True)
    parser.add_argument("--kernel", required=True)
    parser.add_argument("--root", required=True)
    parser.add_argument("--runs", required=True, help="Directory for this run's fresh scratch directory")
    parser.add_argument("--events", required=True)
    parser.add_argument("--source", type=int, default=1)
    parser.add_argument("--mode", default="hello")
    parser.add_argument("--marker", default="")
    parser.add_argument("--block", action="store_true")
    parser.add_argument("--console")
    parser.add_argument("--memory-mib", default="256")
    parser.add_argument("--cpus", default="2")
    args = parser.parse_args()

    scratch_dir = Path(tempfile.mkdtemp(prefix="run-", dir=args.runs))
    cancel = threading.Event()
    signal.signal(signal.SIGUSR1, lambda *_: cancel.set())
    command = [args.owner, "--kernel", args.kernel, "--root", args.root, "--scratch", str(scratch_dir / "scratch.img"),
               "--memory-mib", args.memory_mib, "--cpus", args.cpus]
    if args.console:
        command += ["--console", args.console]
    try:
        with open(args.events, "wb") as events:
            launched = time.time() * 1000
            owner = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=events, env={},
                                     bufsize=0, close_fds=True)
    except OSError:
        shutil.rmtree(scratch_dir, ignore_errors=True)
        raise
    say(event="launched", owner=owner.pid, launched=launched, scratch=str(scratch_dir))
    result = {"owner": owner.pid}
    try:
        hello = read_frame(owner.stdout)
        if hello is None or hello[0] != HELLO:
            raise ProtocolError(f"expected hello, got {hello}")
        say(event="hello")
        owner.stdin.write(frame(OPEN, 0, open_payload(args.source, {"mode": args.mode, "marker": args.marker})))
        answer = b""
        while True:
            kind, ident, payload = read_frame(owner.stdout)
            if kind == ANSWER:
                answer += payload
            elif kind == ANSWER_END:
                break
        say(event="answer", answer=json.loads(answer))
        if args.block:
            owner.stdin.write(frame(CALL, 1, call_payload(0, "block")))
            say(event="blocked")
            while not cancel.wait(0.05):
                if owner.poll() is not None:
                    raise ProtocolError("owner exited while the call was blocked")
            owner.stdin.write(frame(CANCEL, 1))
            owner.stdin.close()
            owner.terminate()
            say(event="cancelled")
        else:
            owner.stdin.write(frame(CLOSE, 0))
            owner.stdin.close()
        rest = owner.stdout.read()
        say(event="eof", trailing=len(rest))
        result["exit"] = owner.wait(timeout=10)
    except (ProtocolError, EOFError, struct.error) as failure:
        owner.kill()
        result["error"] = repr(failure)
        result["exit"] = owner.wait(timeout=10)
    finally:
        shutil.rmtree(scratch_dir, ignore_errors=True)
    say(event="done", **result)


if __name__ == "__main__":
    main()
