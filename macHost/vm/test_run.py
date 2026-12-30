import gzip
import hashlib
import io
import json
from pathlib import Path
import re
import struct
import subprocess
import tarfile
import tempfile
import unittest

import fetch
import images
import parent
import run

GUEST = Path(__file__).resolve().parent / "guest"


class Wire(unittest.TestCase):
    def test_open_matches_helper_wire(self):
        payload = parent.open_payload(7, {"mode": "hello", "marker": "é"})
        self.assertEqual(payload[:12], struct.pack(">qi", 7, 2))
        self.assertEqual(payload[12:], struct.pack(">i", 4) + b"mode" + struct.pack(">i", 5) + b"hello"
                         + struct.pack(">i", 6) + b"marker" + struct.pack(">i", 2) + "é".encode())

    def test_reads_frames_for_the_parent(self):
        stream = io.BytesIO(parent.frame(parent.HELLO, 0) + parent.frame(parent.ANSWER, 0, b"{}")
                            + parent.frame(parent.ANSWER_END, 0))
        self.assertEqual(parent.read_frame(stream), (parent.HELLO, 0, b""))
        self.assertEqual(parent.read_frame(stream), (parent.ANSWER, 0, b"{}"))
        self.assertEqual(parent.read_frame(stream), (parent.ANSWER_END, 0, b""))
        self.assertIsNone(parent.read_frame(stream))

    def test_rejects_a_bad_header_before_reading_its_payload(self):
        bad = [
            struct.pack(">BBii", 2, parent.HELLO, 0, 0),
            struct.pack(">BBii", 1, parent.OPEN, 0, 0),
            struct.pack(">BBii", 1, parent.HELLO, 1, 0),
            struct.pack(">BBii", 1, parent.ANSWER, -1, 1),
            struct.pack(">BBii", 1, parent.ANSWER, 0, 0),
            struct.pack(">BBii", 1, parent.ANSWER, 0, parent.MAX_DATA + 1),
            struct.pack(">BBii", 1, 99, 0, 0),
        ]
        for header in bad:
            with self.subTest(header=header.hex()):
                stream = io.BytesIO(header + b"x")
                with self.assertRaises(parent.ProtocolError):
                    parent.read_frame(stream)
                self.assertEqual(stream.read(), b"x")

    def test_a_cut_frame_is_an_error_not_an_end(self):
        with self.assertRaises(EOFError):
            parent.read_frame(io.BytesIO(parent.frame(parent.ANSWER, 0, b"abc")[:-1]))
        with self.assertRaises(EOFError):
            parent.read_frame(io.BytesIO(b"\x01\x05"))

    def test_probe_uses_the_same_frame_codes(self):
        source = (GUEST / "Probe.java").read_text()
        codes = dict(re.findall(r"(\w+) = (\d+)", source.split("MAX_DATA")[0]))
        for name in ["HELLO", "OPEN", "CALL", "CANCEL", "ANSWER", "ANSWER_END", "CREDIT", "CLOSE"]:
            self.assertEqual(int(codes[name]), getattr(parent, name), name)


class Images(unittest.TestCase):
    def test_cpio_round_trip(self):
        archive = images.Cpio()
        archive.directory("etc")
        archive.file("etc/a", b"12345", 0o600)
        archive.symlink("etc/b", "a")
        entries = images.parse_cpio(archive.finish())
        self.assertEqual([(name, mode & 0o170777, data) for name, mode, data in entries],
                         [("etc", 0o40755, b""), ("etc/a", 0o100600, b"12345"), ("etc/b", 0o120777, b"a")])

    def test_cpio_refuses_duplicates(self):
        archive = images.Cpio()
        archive.file("init", b"")
        with self.assertRaises(ValueError):
            archive.file("init", b"")

    def test_cpio_is_deterministic(self):
        def make():
            archive = images.Cpio()
            archive.file("x", b"y")
            return archive.finish()
        self.assertEqual(make(), make())

    def test_zboot_payload(self):
        kernel = bytearray(0x40)
        kernel[0x38:0x3C] = b"ARM\x64"
        packed = gzip.compress(bytes(kernel))
        header = bytearray(64)
        header[:2], header[4:8] = b"MZ", b"zimg"
        header[8:16] = struct.pack("<II", 64, len(packed))
        header[0x18:0x1C] = b"gzip"
        self.assertEqual(images.zboot_payload(bytes(header) + packed), bytes(kernel))
        with self.assertRaises(ValueError):
            images.zboot_payload(b"MZ\0\0nope" + bytes(64))
        header[0x18:0x1C] = b"zstd"
        with self.assertRaises(ValueError):
            images.zboot_payload(bytes(header) + packed)


class Packages(unittest.TestCase):
    def tar(self, files):
        out = io.BytesIO()
        with tarfile.open(fileobj=out, mode="w") as archive:
            for name, data in files.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        return gzip.compress(out.getvalue())

    def test_gzip_members(self):
        a, b = gzip.compress(b"one"), gzip.compress(b"two")
        self.assertEqual(fetch.gzip_members(a + b), [a, b])
        with self.assertRaises(ValueError):
            fetch.gzip_members(a + b[:-4])

    def test_package_info_keeps_the_first_value(self):
        info = fetch.package_info("# comment\npkgname = x\ndatahash = 1\npkgname = y\n")
        self.assertEqual(info, {"pkgname": "x", "datahash": "1"})

    def test_verify_apk_needs_the_signature_and_the_data_hash(self):
        fetch.BUILD.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=fetch.BUILD) as work:
            work = Path(work)
            keys = work / "keys"
            keys.mkdir()
            subprocess.run(["openssl", "genrsa", "-out", work / "key.pem", "2048"], check=True, capture_output=True)
            subprocess.run(["openssl", "rsa", "-in", work / "key.pem", "-pubout", "-out", keys / "test.rsa.pub"],
                           check=True, capture_output=True)
            data = self.tar({"bin/x": b"payload"})

            def package(data_hash, signed_by="key.pem"):
                control = self.tar({".PKGINFO": f"pkgname = x\npkgver = 1\ndatahash = {data_hash}\n".encode()})
                (work / "control").write_bytes(control)
                signature = subprocess.run(["openssl", "dgst", "-sha1", "-sign", work / signed_by, work / "control"],
                                           check=True, capture_output=True).stdout
                path = work / "x.apk"
                path.write_bytes(self.tar({".SIGN.RSA.test.rsa.pub": signature}) + control + data)
                return path

            good = hashlib.sha256(data).hexdigest()
            info, body = fetch.verify_apk(package(good), keys)
            self.assertEqual((info["pkgname"], body), ("x", data))
            with self.assertRaises(ValueError):
                fetch.verify_apk(package("0" * 64), keys)
            subprocess.run(["openssl", "genrsa", "-out", work / "other.pem", "2048"], check=True, capture_output=True)
            with self.assertRaises(subprocess.CalledProcessError):
                fetch.verify_apk(package(good, "other.pem"), keys)


class Recipes(unittest.TestCase):
    def test_pins_are_https_and_sha256(self):
        for name, pin in fetch.pins().items():
            with self.subTest(name=name):
                self.assertTrue(pin["url"].startswith("https://"))
                self.assertRegex(pin["sha256"], r"^[0-9a-f]{64}$")

    def test_kernel_source_agrees_everywhere(self):
        self.assertIn(f"/{run.KERNEL_SOURCE}.tar.xz", fetch.pins()["kernel-source"]["url"])
        self.assertIn(f"SOURCE={run.KERNEL_SOURCE}\n", (GUEST / "build.sh").read_text())
        self.assertIn(f"Linux/arm64 {run.KERNEL_SOURCE.split('-')[1]} ", (GUEST / "kernel.config").read_text())

    def test_committed_config_applies_the_whole_fragment(self):
        config = set((GUEST / "kernel.config").read_text().splitlines())
        for line in (GUEST / "kernel.fragment").read_text().splitlines():
            if line.startswith("CONFIG_") or re.match(r"# CONFIG_\w+ is not set", line):
                self.assertIn(line, config)

    def test_guest_kernel_has_no_modules_network_stack_or_initramfs(self):
        config = (GUEST / "kernel.config").read_text()
        for option in ["MODULES", "INET", "UNIX", "BLK_DEV_INITRD", "VIRTIO_NET", "VIRTIO_FS", "FUSE_FS", "DRM",
                       "SOUND", "USB_SUPPORT", "HW_RANDOM_VIRTIO", "VIRTIO_BALLOON", "NET_9P"]:
            self.assertNotIn(f"\nCONFIG_{option}=y", config, option)

    def test_owner_attaches_no_forbidden_device(self):
        source = (Path(__file__).resolve().parent / "owner/Owner.swift").read_text()
        for name in ["VZNATNetworkDeviceAttachment", "VZSharedDirectory", "VZSpiceAgent", "VZVirtioEntropy",
                     "VZVirtioTraditionalMemoryBalloon", "VZMacGraphics", "VZVirtioGraphics", "VZUSB", "VZVirtioSound"]:
            self.assertNotIn(name, source, name)
        self.assertIn("readOnly: true", source)

    def test_owner_and_init_agree_on_the_port(self):
        owner = (Path(__file__).resolve().parent / "owner/Owner.swift").read_text()
        init = (GUEST / "init.c").read_text()
        self.assertEqual(re.search(r"let port: UInt32 = (\d+)", owner)[1], re.search(r"#define PORT (\d+)", init)[1])


class Results(unittest.TestCase):
    def test_device_tree_difference(self):
        first = "/chosen/kaslr-seed 8 aa\n/memory/reg 16 bb\n/only-first 1 cc"
        second = "/chosen/kaslr-seed 8 dd\n/memory/reg 16 bb\n/only-second 1 ee"
        self.assertEqual(run.differing_properties(first, second),
                         ["/chosen/kaslr-seed", "/only-first", "/only-second"])

    def test_peak_sums_owner_and_vm_per_sample(self):
        samples = [(0, (10, 20), (100, 200)), (1, (5, 5), None), (2, None, (300, 50))]
        self.assertEqual(run.peak(samples), dict(residentBytes=300, footprintBytes=220, samples=3))
        self.assertEqual(run.peak([]), dict(residentBytes=0, footprintBytes=0, samples=0))

    def test_recorded_checks_are_booleans(self):
        if not run.MEASUREMENT.exists():
            self.skipTest("no recorded results")
        data = json.loads(run.MEASUREMENT.read_text())
        for section, value in data.items():
            if isinstance(value, dict) and "checks" in value:
                for name, passed in value["checks"].items():
                    self.assertIsInstance(passed, bool, f"{section}: {name}")


if __name__ == "__main__":
    unittest.main()
