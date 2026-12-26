#!/usr/bin/env -S python3 -B
"""Serve a private Renkan fixture repository and numbered chapters until Ctrl-C."""

import argparse
import gzip
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import os
from pathlib import Path
import signal
import struct
import sys
import time
import zlib

import ui

HERE = Path(__file__).resolve().parent
BUILD = HERE / "demoSource/build"
LOG = HERE.parents[1] / "build/demo-source/pages.log"
ORIGIN = "http://127.0.0.1:8080"
REMOTE = "tcp:8080"
CHAPTERS = 6
PAGES = 24


def varint(number):
    number &= (1 << 64) - 1
    result = bytearray()
    while number >= 128:
        result.append(128 | (number & 127))
        number >>= 7
    return bytes(result) + bytes([number])


def field(number, value):
    if isinstance(value, int):
        return varint(number << 3) + varint(value)
    if isinstance(value, str):
        value = value.encode()
    return varint(number << 3 | 2) + varint(len(value)) + value


def catalog(certificate):
    name = "Renkan offline fixture"
    source = (field(1, -0x52454E4B414E444D) + field(2, name) + field(3, "en") + field(4, ORIGIN))
    package = (field(1, name) + field(2, "app.renkan.fixture.offline") +
               field(3, field(1, ORIGIN + "/demo.apk")) + field(4, "1.6") +
               field(5, 1) + field(6, "1.6.1") + field(7, 1) + field(8, source))
    index = (field(1, name) + field(2, "RK") + field(3, hashlib.sha256(certificate).hexdigest()) +
             field(4, field(1, ORIGIN)) + field(101, field(1, package)))
    return gzip.compress(index, mtime=0)


# Each row of a digit or letter is three bits wide.
GLYPHS = dict(zip("0123456789CHPAGE", (
    "75557", "26227", "71747", "71717", "55711", "74717", "74757", "71111",
    "75757", "75717", "74447", "55755", "75744", "25755", "74557", "74647",
)))


def page_png(chapter, page):
    width, height = 600, 900
    rows = [bytearray([248]) * width for _ in range(height)]

    def box(x, y, w, h, shade):
        for row in rows[y:y + h]:
            row[x:x + w] = bytes([shade]) * w

    def label(text, top, size):
        left = (width - (4 * len(text) - 1) * size) // 2
        for i, char in enumerate(text):
            for y, bits in enumerate(GLYPHS[char]):
                for x in range(3):
                    if int(bits) & (4 >> x):
                        box(left + (4 * i + x) * size, top + y * size, size, size, 32)

    label(f"CH{chapter:02}", 100, 20)
    label("PAGE", 320, 10)
    label(f"{page:02}", 425, 60)
    box(60, 810, 480, 12, 205)
    box(60, 810, 480 * page // PAGES, 12, 32)

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    header = struct.pack(">IIBBBBB", width, height, 8, 0, 0, 0, 0)
    pixels = b"".join(b"\0" + row for row in rows)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


def handler(delay):
    assets = {
        "/index.pb": ("application/octet-stream", catalog((BUILD / "demo.der").read_bytes())),
        "/demo.apk": ("application/vnd.android.package-archive", (BUILD / "outputs/apk/release/demoSource-release.apk").read_bytes()),
        "/title": ("text/plain", b"Renkan Offline Demo"),
        "/chapters": ("text/plain", "\n".join(map(str, range(CHAPTERS, 0, -1))).encode()),
    }
    pages = {}
    for chapter in range(1, CHAPTERS + 1):
        path = f"/chapters/{chapter}"
        paths = [f"{path}/{page}.png" for page in range(1, PAGES + 1)]
        assets[path] = ("text/plain", "\n".join(paths).encode())
        for page, url in enumerate(paths, 1):
            pages[url] = (chapter, page)

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            if self.path in pages:
                with LOG.open("a") as log:
                    print(time.strftime("%Y-%m-%d %H:%M:%S"), self.path, file=log)
                time.sleep(delay)
                kind, data = "image/png", page_png(*pages[self.path])
            elif self.path in assets:
                kind, data = assets[self.path]
            else:
                self.send_error(404)
                return
            try:
                self.send_response(200)
                self.send_header("Content-Type", kind)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                pass  # Pausing can close the request before the page arrives.

    return Handler


def serve(serial, delay):
    stopping = False

    def stop(signum, frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGINT, stop)
    signal.signal(signal.SIGTERM, stop)
    LOG.parent.mkdir(parents=True, exist_ok=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), handler(delay)) as server:
        local = f"tcp:{server.server_port}"
        server.timeout = 0.25
        ui.adb(["reverse", "--no-rebind", REMOTE, local], serial)
        try:
            print(f"Add {ORIGIN}/index.pb in Renkan fixture. Ctrl-C stops the source.", flush=True)
            while not stopping:
                server.handle_request()
        finally:
            rules = ui.adb(["reverse", "--list"], serial).splitlines()
            if any(line.split()[-2:] == [REMOTE, local] for line in rules):
                ui.adb(["reverse", "--remove", REMOTE], serial)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start"])
    parser.add_argument("--serial", default=os.environ.get("ANDROID_SERIAL"))
    parser.add_argument("--delay", type=ui.seconds, default=0.75, help="seconds per image (default 0.75)")
    args = parser.parse_args()
    if not args.serial:
        parser.error("Select the device with --serial or ANDROID_SERIAL.")
    try:
        serve(args.serial, args.delay)
    except (ui.DeviceGone, ui.SetupError):
        sys.exit("adb reverse failed. Check the selected device and the mapping for tcp:8080.")
    except FileNotFoundError:
        sys.exit("Build the demo extension before starting the source.")
    except OSError as error:
        sys.exit(f"Could not run the demo source: {error.strerror}")


if __name__ == "__main__":
    main()
