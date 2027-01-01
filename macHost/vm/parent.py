#!/usr/bin/env python3
"""The Renkan-side parent of one source run: starts the owner, speaks ADR 0043's frames, then ends it.

It prints one JSON line per milestone on standard output. With --block it sends a call the guest never
answers, prints "blocked" and waits; SIGUSR1 then cancels the run the way the supervisor ends a helper
unasked: cancel the call, close the connection, terminate the owner and wait for its exit. SIGUSR2 kills the
owner at any point. Only this process may signal the owner: it is the owner's parent and has not reaped it, so
its PID cannot name another process.
"""
import argparse
import json
import os
from pathlib import Path
import select
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import threading
import time

VERSION = 1
HELLO, OPEN, CALL, CANCEL, ANSWER, ANSWER_END, CREDIT, CLOSE = 1, 2, 3, 4, 5, 6, 7, 13
HEADER = struct.Struct(">BBii")
MAX_DATA = 64 * 1024
ANSWER_WINDOW = 256 * 1024
TO_PARENT = {HELLO: (0, 0), ANSWER: (1, MAX_DATA), ANSWER_END: (0, 0)}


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


def read_frame(stream, expected=TO_PARENT, call=0, credit=ANSWER_WINDOW):
    """The next frame for the parent, checked before its payload is read. None when the stream ends between frames."""
    first = stream.read(1)
    if not first:
        return None
    version, kind, ident, length = HEADER.unpack(first + read_exact(stream, HEADER.size - 1))
    if version != VERSION:
        raise ProtocolError(f"version {version}")
    if kind not in TO_PARENT or kind not in expected or ident != call:
        raise ProtocolError(f"unexpected type {kind} or ID {ident}")
    shortest, longest = TO_PARENT[kind]
    if not shortest <= length <= min(longest, credit):
        raise ProtocolError(f"type {kind} cannot carry {length} bytes")
    return kind, ident, read_exact(stream, length)


def required_frame(stream, expected, call=0, credit=ANSWER_WINDOW):
    record = read_frame(stream, expected, call, credit)
    if record is None:
        raise EOFError("expected another frame")
    return record


def read_answer(stream):
    answer = bytearray()
    while True:
        kind, _, payload = required_frame(stream, (ANSWER, ANSWER_END), credit=ANSWER_WINDOW - len(answer))
        if kind == ANSWER_END:
            return answer
        answer.extend(payload)


def expect_blocked(stream):
    if required_frame(stream, (ANSWER,), call=1, credit=7)[2] != b"blocked":
        raise ProtocolError("expected blocked acknowledgement for call 1")


def expect_eof(stream):
    if stream.read(1):
        raise ProtocolError("unexpected trailing bytes")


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
    parser.add_argument("--input-pipe", nargs=2, type=int)
    parser.add_argument("--memory-mib", default="256")
    parser.add_argument("--cpus", default="2")
    parser.add_argument("--no-disclaim", action="store_true",
                        help="Start the owner directly, as the app would, instead of through the probe launcher")
    args = parser.parse_args()

    scratch_dir = Path(tempfile.mkdtemp(prefix="run-", dir=args.runs))
    cancel = threading.Event()
    signal.signal(signal.SIGUSR1, lambda *_: cancel.set())
    started = []
    signal.signal(signal.SIGUSR2, lambda *_: started and started[0].kill())
    launcher = [] if args.no_disclaim else [str(Path(__file__).resolve().parent / "build/bin/launch")]
    command = [*launcher, args.owner, "--kernel", args.kernel, "--root", args.root, "--scratch", str(scratch_dir / "scratch.img"),
               "--memory-mib", args.memory_mib, "--cpus", args.cpus]
    try:
        with open(args.events, "wb") as events:
            monotonic = time.clock_gettime(time.CLOCK_MONOTONIC)
            launched = time.time() * 1000
            source = args.input_pipe[0] if args.input_pipe else subprocess.PIPE
            owner = subprocess.Popen(command, stdin=source, stdout=subprocess.PIPE, stderr=events, env={}, bufsize=0)
            started.append(owner)
    except OSError:
        shutil.rmtree(scratch_dir, ignore_errors=True)
        raise
    if args.input_pipe:
        os.close(args.input_pipe[0])
        owner.stdin = os.fdopen(args.input_pipe[1], "wb", buffering=0)
    say(event="launched", owner=owner.pid, launched=launched, monotonic=monotonic, scratch=str(scratch_dir))
    result = {"owner": owner.pid}
    try:
        required_frame(owner.stdout, (HELLO,))
        say(event="hello")
        owner.stdin.write(frame(OPEN, 0, open_payload(args.source, {"mode": args.mode, "marker": args.marker})))
        answer = read_answer(owner.stdout)
        say(event="answer", answer=json.loads(answer))
        if args.block:
            owner.stdin.write(frame(CALL, 1, call_payload(0, "block")))
            expect_blocked(owner.stdout)
            say(event="blocked")
            while not cancel.is_set():
                if select.select([sys.stdin], [], [], 0.05)[0]:
                    command = sys.stdin.readline().strip()
                    if command == "cancel":
                        cancel.set()
                    elif command == "kill":
                        owner.kill()
                    elif command == "terminate":
                        owner.terminate()
                    elif not command:
                        raise ProtocolError("runner closed control pipe")
                    else:
                        raise ProtocolError("unknown control command")
                if owner.poll() is not None:
                    raise ProtocolError("owner exited while the call was blocked")
            owner.stdin.write(frame(CANCEL, 1))
            owner.stdin.close()
            owner.terminate()
            say(event="cancelled")
        else:
            owner.stdin.write(frame(CLOSE, 0))
            owner.stdin.close()
        result["exit"] = owner.wait(timeout=10)
        expect_eof(owner.stdout)
        say(event="eof", trailing=0)
    except (ProtocolError, EOFError, struct.error, subprocess.TimeoutExpired, ValueError, OSError) as failure:
        owner.kill()
        result["error"] = repr(failure)
        result["exit"] = owner.wait(timeout=10)
    finally:
        result["scratchFileLeft"] = (scratch_dir / "scratch.img").exists()
        shutil.rmtree(scratch_dir, ignore_errors=True)
    say(event="done", **result)


if __name__ == "__main__":
    main()
