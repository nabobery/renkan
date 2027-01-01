import gzip
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tarfile
import tempfile
import time
import unittest
from unittest import mock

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

    def test_open_requires_its_own_data_and_end(self):
        for data in [b"", parent.frame(parent.ANSWER, 0, b"x")]:
            with self.assertRaises(EOFError):
                parent.read_answer(io.BytesIO(data))
        for data in [parent.frame(parent.HELLO, 0), parent.frame(parent.ANSWER, 1, b"x"),
                     parent.frame(parent.ANSWER_END, 1)]:
            with self.assertRaises(parent.ProtocolError):
                parent.read_answer(io.BytesIO(data))

    def test_answer_credit_and_trailing_bytes(self):
        chunk = parent.frame(parent.ANSWER, 0, b"x" * parent.MAX_DATA)
        self.assertEqual(len(parent.read_answer(io.BytesIO(chunk * 4 + parent.frame(parent.ANSWER_END, 0)))), 262144)
        with self.assertRaises(parent.ProtocolError):
            parent.read_answer(io.BytesIO(chunk * 5))
        stream = io.BytesIO(b"x" * 100)
        with self.assertRaises(parent.ProtocolError):
            parent.expect_eof(stream)
        self.assertEqual(stream.tell(), 1)

    def test_rejects_wrong_call_before_waiting_for_its_payload(self):
        with self.assertRaises(parent.ProtocolError):
            parent.read_answer(io.BytesIO(parent.frame(parent.ANSWER, 1, b"x")[:-1]))

    def test_block_requires_guest_ack_for_the_call(self):
        for data in [parent.frame(parent.ANSWER, 0, b"blocked"), parent.frame(parent.ANSWER_END, 1),
                     parent.frame(parent.ANSWER, 1, b"ready")]:
            with self.assertRaises(parent.ProtocolError):
                parent.expect_blocked(io.BytesIO(data))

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

    def test_interrupted_key_extraction_is_not_published_and_partial_cache_is_rebuilt(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            rootfs = work / "alpine-minirootfs"
            rootfs.write_bytes(self.tar({"./etc/apk/keys/one": b"first", "./etc/apk/keys/two": b"second"}))
            keys = work / "apk-keys"
            with mock.patch("fetch.BUILD", work):
                with mock.patch.object(Path, "write_bytes", side_effect=[5, OSError("interrupted")]):
                    with self.assertRaisesRegex(OSError, "interrupted"):
                        fetch.apk_keys(rootfs)
                self.assertFalse(keys.exists())
                keys.mkdir()
                (keys / "one").write_bytes(b"partial")
                self.assertEqual(fetch.apk_keys(rootfs), keys)
                self.assertEqual((keys / "one").read_bytes(), b"first")
                self.assertEqual((keys / "two").read_bytes(), b"second")
                (keys / "two").write_bytes(b"truncated")
                fetch.apk_keys(rootfs)
                self.assertEqual((keys / "two").read_bytes(), b"second")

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
    def test_toolchain_rejects_wrong_package_before_install_and_wrong_version_after(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            for name in ["in", "out", "apk-cache"]:
                (work / name).mkdir()
            package = work / "apk-cache/test.apk"
            package.write_bytes(b"expected")
            (work / "in/buildenv-packages").write_text("test")
            lock = work / "in/buildenv.lock"
            lock.write_text(f"installed test-1\napk {fetch.sha256(package)}  test.apk\n")
            apk = work / "apk"
            apk.write_text('#!/bin/sh\ncase "$1 $2" in "add "*) touch installed;; "info -v") echo test-1;; esac\n')
            apk.chmod(0o755)

            def install():
                return subprocess.run(["sh", GUEST / "install.sh"], cwd=work, capture_output=True,
                                      env=dict(os.environ, PATH=f"{work}:{os.environ['PATH']}")).returncode

            package.write_bytes(b"changed")
            self.assertNotEqual(install(), 0)
            self.assertFalse((work / "installed").exists())
            package.write_bytes(b"expected")
            self.assertEqual(install(), 0)
            self.assertTrue((work / "installed").exists())
            lock.write_text(lock.read_text().replace("test-1", "test-2"))
            self.assertNotEqual(install(), 0)

    def test_staging_requires_two_matching_pairs_before_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            out = Path(directory)
            with mock.patch.object(run, "OUT", out), mock.patch.object(run, "ASSETS", out / "assets"):
                for name in ["Image.1", "Image.2", "root.1.img"]:
                    (out / name).write_bytes(b"one")
                with self.assertRaises(FileNotFoundError):
                    run.stage_assets()
                (out / "root.2.img").write_bytes(b"two")
                with self.assertRaisesRegex(ValueError, "builds differ"):
                    run.stage_assets()
                (out / "root.2.img").write_bytes(b"one")
                with self.assertRaisesRegex(ValueError, "missing or stale"):
                    run.stage_assets()
                self.assertFalse(run.ASSETS.exists())

    def test_kernel_rebuild_cannot_refresh_the_root_images_input_hashes(self):
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            for name in run.build_inputs():
                (work / name).parent.mkdir(exist_ok=True, parents=True)
                shutil.copy2(run.ROOT / name, work / name)
            share = work / "share"
            out = share / "out"
            (work / "work.img").touch()

            def build(step, number):
                output = out / (f"Image.{number}" if step == "kernel" else f"root.{number}.img")

                def launch(command, stdout, **kwargs):
                    output.write_bytes(step.encode())
                    stdout.write(f"build: {step} {number} done\n".encode())

                with mock.patch("run.subprocess.run", side_effect=launch):
                    run.build_job(step, str(number))

            with mock.patch.multiple(run, ROOT=work, BUILD=work, SHARE=share, OUT=out,
                                     ASSETS=work / "assets", SHARE_INPUTS={}), \
                    mock.patch("run.fetch.fetch"), mock.patch("run.images.build_environment"), \
                    mock.patch("run.builder"), mock.patch("builtins.print"):
                for step in ("kernel", "rootfs"):
                    for number in (1, 2):
                        build(step, number)
                run.stage_assets()
                (work / "guest/Probe.java").write_text("new probe")
                build("kernel", 1)
                with self.assertRaisesRegex(ValueError, "root"):
                    run.stage_assets()
                build("rootfs", 1)
                with self.assertRaisesRegex(ValueError, "root"):
                    run.stage_assets()
                build("rootfs", 2)
                run.stage_assets()
                for number in (1, 2):
                    (out / f"Image.{number}").write_bytes(b"other kernel")
                with self.assertRaisesRegex(ValueError, "Image"):
                    run.stage_assets()

    @unittest.skipUnless(os.uname().sysname == "Darwin", "requires Darwin pipe semantics")
    def test_owner_watches_input_before_boot_without_reading_early_frames(self):
        owner = (run.ROOT / "owner/Owner.swift").read_text()
        self.assertIn("watchParentInput(", owner)
        self.assertLess(owner.index("owner.inputWatch = watchParentInput("), owner.index("machine.start {"))
        helper = owner[owner.index("func watchParentInput("):owner.index("final class Owner:")]
        script = """import Darwin
import Foundation
""" + helper + """
let pipe = Pipe()
let input = pipe.fileHandleForReading
let output = pipe.fileHandleForWriting
output.write(FileHandle.standardInput.readDataToEndOfFile())
var closed = false
let watcher = watchParentInput(input.fileDescriptor) {
    guard closed else { exit(1) }
    FileHandle.standardOutput.write(input.readDataToEndOfFile())
    exit(0)
}
DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(100)) {
    closed = true
    output.closeFile()
}
dispatchMain()
"""
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "check.swift"
            source.write_text(script)
            for early in (b"", parent.frame(parent.OPEN, 0, b"early")):
                result = subprocess.run(["xcrun", "swift", source], input=early, capture_output=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout, early)

    def test_receiver_initialises_log_before_handlers_and_signals_readiness_after(self):
        source = (run.ROOT / "events/receiver.m").read_text()
        create = source.index("createFileAtPath:@LOG_PATH")
        self.assertLess(source.index("applicationWillFinishLaunching:"), create)
        self.assertLess(create, source.index("setEventHandler:"))
        self.assertEqual(source.count("createFileAtPath:@LOG_PATH"), 1)
        self.assertLess(source.rindex("setEventHandler:"), source.index("createFileAtPath:@READY_PATH"))

    def test_both_gradle_variants_use_isolated_build_directories(self):
        with mock.patch("run.subprocess.run") as invoke:
            for variant in ("probe", "baseline"):
                image = run.gradle_dmg(variant)
                command = invoke.call_args.args[0]
                self.assertIn("--init-script", command)
                script = command[command.index("--init-script") + 1]
                self.assertIn("layout.buildDirectory.set", script.read_text())
                output = run.PACKAGE / "gradle" / variant
                self.assertIn(f"-Prenkan.vmBuildRoot={output}", command)
                self.assertTrue(image.is_relative_to(output / "desktopApp"))
                self.assertTrue(output.is_relative_to(run.BUILD))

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
                     "VZVirtioTraditionalMemoryBalloon", "VZMacGraphics", "VZVirtioGraphics", "VZUSB", "VZVirtioSound",
                     "VZVirtioConsoleDeviceSerialPortConfiguration", "VZFileHandleSerialPortAttachment", "serialPorts",
                     "--console", "try!", "as!"]:
            self.assertNotIn(name, source, name)
        self.assertIn("readOnly: true", source)

    def test_owner_and_init_agree_on_the_port(self):
        owner = (Path(__file__).resolve().parent / "owner/Owner.swift").read_text()
        init = (GUEST / "init.c").read_text()
        self.assertEqual(re.search(r"let port: UInt32 = (\d+)", owner)[1], re.search(r"#define PORT (\d+)", init)[1])


class Observer(unittest.TestCase):
    def setUp(self):
        self.trial = run.Run.__new__(run.Run)
        self.trial.parent = mock.Mock()
        self.trial.parent.poll.return_value = None
        self.trial.before = {(10, 41)}
        self.trial.owner = 20
        self.trial.owner_path = "owner"
        self.trial.scratch = self.trial.xpc = None
        self.trial.keeper = None
        self.trial.others = set()
        self.trial.kq = None

    VM = ("/" + run.XPC, (1000, 0, 250, 0))

    def named(self, pid=30, sec=1000, usec=250):
        return [{"event": "attributed", "vm": pid, "vmStartSec": sec, "vmStartUsec": usec}]

    def attribute(self, inventory, events, identities, responsible=20):
        with mock.patch("run.xpc_processes", return_value=inventory), \
                mock.patch.object(run.Run, "events", return_value=events), \
                mock.patch("run.identity", side_effect=identities), \
                mock.patch("run.responsible_pid", return_value=responsible), \
                mock.patch("run.bsd_info", return_value=(1, (1000, 0, 250, 0))), \
                mock.patch("run.exit_watch", return_value=(None, set())):
            return self.trial.find_vm(timeout=0.01)

    @mock.patch("run.os.kill")
    def test_owner_names_its_vm_beside_a_decoy_and_nothing_is_signalled(self, kill):
        self.trial.others = {(10, 41)}
        current = lambda pid: ("owner", 42) if pid == 20 else self.VM
        ppid = self.attribute({(10, 41): 1, (30, (1000, 0, 250, 0)): 1}, self.named(), current)
        self.assertEqual(ppid, 1)
        self.assertEqual(self.trial.xpc, 30)
        self.assertEqual(self.trial.link, "socket-peer")
        self.assertTrue(self.trial.cross_check["onlyNewVMIsNamed"])
        self.trial.cleanup()
        kill.assert_not_called()

    def test_a_second_new_vm_is_recorded_but_does_not_change_the_named_vm(self):
        current = lambda pid: ("owner", 42) if pid == 20 else self.VM
        self.attribute({(30, (1000, 0, 250, 0)): 1, (40, (1001, 0, 0, 0)): 1}, self.named(), current)
        self.assertEqual(self.trial.xpc, 30)
        self.assertFalse(self.trial.cross_check["onlyNewVMIsNamed"])

    def test_owner_that_cannot_name_its_vm_is_inconclusive(self):
        with self.assertRaisesRegex(run.Inconclusive, "could not name"):
            self.attribute({}, [{"event": "attribution-failed", "reason": "peer gone"}], lambda pid: None)
        self.assertIsNone(self.trial.xpc)

    def test_named_vm_with_another_start_time_is_inconclusive(self):
        current = lambda pid: ("owner", 42) if pid == 20 else self.VM
        with self.assertRaisesRegex(run.Inconclusive, "start time"):
            self.attribute({}, self.named(usec=251), current)

    def test_named_process_that_is_not_a_vz_service_is_inconclusive(self):
        current = lambda pid: ("owner", 42) if pid == 20 else ("/usr/bin/true", (1000, 0, 250, 0))
        with self.assertRaisesRegex(run.Inconclusive, "not this owner"):
            self.attribute({}, self.named(), current)

    def test_vm_replaced_during_attribution_is_inconclusive(self):
        seen = iter([("owner", 42), self.VM, ("owner", 42), ("/" + run.XPC, (1000, 0, 251, 0))])
        with self.assertRaisesRegex(run.Inconclusive, "replaced"):
            self.attribute({}, self.named(), lambda pid: next(seen))

    def test_exit_watch_refuses_a_pid_reused_before_registration(self):
        with mock.patch("run.identity", return_value=("other", (1, 0, 0, 0))):
            with self.assertRaisesRegex(run.Inconclusive, "replaced"):
                run.exit_watch([(os.getpid(), ("self", (0, 0, 0, 0)))])

    def test_unnamed_vm_rule_counts_only_vms_started_since_the_run(self):
        with mock.patch("run.xpc_processes", return_value={(10, (999, 0, 0, 0)): 1, (30, (1000, 0, 500_000, 0)): 1}):
            self.assertEqual(run.vz_started_since(1_000_000), [30])
            self.assertEqual(run.vz_started_since(1_000_600), [])

    def test_surviving_unrelated_vm_makes_the_result_inconclusive(self):
        self.trial.xpc = 30
        self.trial.xpc_identity = ("/" + run.XPC, 44)
        with mock.patch("run.xpc_processes", return_value={(10, 41): 1, (40, 45): 1}):
            with self.assertRaises(run.Inconclusive):
                self.trial.check_inventory()

    def test_baseline_pid_with_a_new_start_time_is_a_new_vm(self):
        with mock.patch("run._libproc") as lib, mock.patch("run.pid_path", return_value="/" + run.XPC), \
                mock.patch("run.bsd_info", side_effect=[(1, 42), (1, 43)]):
            def inventory(buffer, size):
                if buffer is not None:
                    buffer[0] = 10
                return 1

            lib.proc_listallpids.side_effect = inventory
            self.trial.before = set(run.xpc_processes())
            with self.assertRaises(run.Inconclusive):
                self.trial.check_inventory()

    def test_owner_exit_alone_does_not_confirm_termination(self):
        self.trial.owner_identity = ("owner", 1)
        self.trial.xpc = 30
        self.trial.xpc_identity = ("vm", 2)
        with mock.patch("run.xpc_processes", return_value={(10, 41): 1}), \
                mock.patch("run.identity", side_effect=[None, ("vm", 2), None]), \
                mock.patch("time.monotonic", side_effect=[1, 1.001, 1.002, 1.009]):
            owner_ms, vm_ms = self.trial.wait_for_exit(1)
        self.assertAlmostEqual(owner_ms, 1)
        self.assertAlmostEqual(vm_ms, 9)

    def test_exit_is_distinct_from_pid_reuse_and_observation_failure(self):
        with mock.patch("run.identity", return_value=None):
            self.assertTrue(run.gone(20, ("owner", 42)))
        with mock.patch("run.identity", return_value=("owner", 43)):
            with self.assertRaisesRegex(run.Inconclusive, "replaced"):
                run.gone(20, ("owner", 42))
        with mock.patch("run._libproc") as lib, mock.patch("ctypes.get_errno", return_value=1):
            lib.proc_pidpath.return_value = 0
            with self.assertRaisesRegex(run.Inconclusive, "proc_pidpath"):
                run.gone(20, ("owner", 42))


class Results(unittest.TestCase):
    def test_rebuilding_drops_passes_for_a_different_owner(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.os.chdir"), \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), \
                mock.patch("run.sys.argv", ["run.py", "--build-only"]), mock.patch("run.host", return_value="mac"), \
                mock.patch("run.build_owner", return_value={"cdhash": "first"}) as owner, \
                mock.patch("run.stage_assets", return_value={"Image": {"first": "k"}, "root.img": {"first": "r"}}):
            run.main()
            run.save(run.measurements(), "gate1", {"checks": {"old": True}})
            run.main()
            self.assertIn("gate1", json.loads(run.MEASUREMENT.read_text()))
            owner.return_value = {"cdhash": "second"}
            run.main()
            recorded = json.loads(run.MEASUREMENT.read_text())
            self.assertNotIn("gate1", recorded)
            self.assertEqual(recorded["superseded"][0]["owner"], {"cdhash": "first"})
            self.assertEqual(recorded["superseded"][0]["gates"]["gate1"]["checks"], {"old": True})

    def test_host_change_alone_drops_prior_passes(self):
        with tempfile.TemporaryDirectory() as directory, \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), \
                mock.patch("run.host", return_value="macOS 26.5 (A), Mac1,1") as host, \
                mock.patch("run.build_owner", return_value={"cdhash": "owner"}), \
                mock.patch("run.stage_assets", return_value={}):
            run.save(run.record_build(), "gate1", {"checks": {"old": True}})
            host.return_value = "macOS 26.5 (A), Mac2,1"
            self.assertNotIn("gate1", run.record_build())

    def test_host_identifies_model_as_well_as_os_and_build(self):
        values = {"sw_vers": {"-productVersion": "26.5", "-buildVersion": "25F84"},
                  "sysctl": {"hw.model": "Mac16,1"}, "xcodebuild": {"-version": "Xcode 26"}}
        with mock.patch("run.subprocess.check_output", side_effect=lambda cmd, **kw: values[cmd[0]][cmd[-1]]):
            label = run.host()
        for value in ("26.5", "25F84", "Mac16,1"):
            self.assertIn(value, label)

    def test_report_rejects_stale_and_unfingerprinted_passes(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.os.chdir"), \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), \
                mock.patch("run.sys.argv", ["run.py"]), mock.patch("sys.stdout", new_callable=io.StringIO) as output:
            data = dict(host="mac", owner={"cdhash": "new"}, guestBuilds={"Image": {"first": "k"}, "root.img": {"first": "r"}},
                        buildInputs={"guest/Probe.java": "source"}, gate1=dict(checks={"old": True}, fingerprint="old"),
                        gate2=dict(checks={"legacy": True}))
            run.MEASUREMENT.write_text(json.dumps(data))
            run.main()
            self.assertNotIn("PASS", output.getvalue())
            self.assertEqual(output.getvalue().count("STALE"), 2)

    def test_report_marks_every_gate_stale_when_the_checkout_drifted(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.os.chdir"), \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), \
                mock.patch("run.sys.argv", ["run.py"]), mock.patch("sys.stdout", new_callable=io.StringIO) as output, \
                mock.patch("run.build_inputs", return_value={"guest/Probe.java": "edited"}):
            data = dict(host="mac", owner={"cdhash": "o"}, guestBuilds={}, buildInputs={"guest/Probe.java": "measured"})
            data["gate1"] = dict(checks={"passed": True}, fingerprint=run.fingerprint(data))
            run.MEASUREMENT.write_text(json.dumps(data))
            run.main()
            self.assertNotIn("PASS", output.getvalue())
            self.assertIn("guest/Probe.java", output.getvalue())
            self.assertIn("gate1 STALE", output.getvalue())

    def test_fingerprint_covers_each_build_component(self):
        build = dict(host="mac", owner={"cdhash": "owner"}, guestBuilds={"Image": {"first": "k"}, "root.img": {"first": "r"}},
                     buildInputs={"guest/Probe.java": "source", "guest/buildenv.lock": "packages"})
        original = run.fingerprint(build)
        for section, key in [(build["owner"], "cdhash"), (build["guestBuilds"]["Image"], "first"),
                             (build["guestBuilds"]["root.img"], "first"), (build["buildInputs"], "guest/Probe.java"),
                             (build["buildInputs"], "guest/buildenv.lock")]:
            with mock.patch.dict(section, {key: "changed"}):
                self.assertNotEqual(run.fingerprint(build), original)

    def test_failed_or_empty_dmesg_cannot_prove_marker_absence(self):
        for present in (True, False):
            report = dict(kernelLogHasMarker=present, kernelLogLines=138)
            with self.subTest(marker_present=present):
                self.assertFalse(run.kernel_log_matches(report, marker_present=present))
                report["kernelLogExit"] = 1
                self.assertFalse(run.kernel_log_matches(report, marker_present=present))
                report["kernelLogExit"] = 0
                self.assertTrue(run.kernel_log_matches(report, marker_present=present))
                self.assertFalse(run.kernel_log_matches(report, marker_present=not present))
                report["kernelLogLines"] = 0
                self.assertFalse(run.kernel_log_matches(report, marker_present=present))

    def test_only_complete_reset_scans_pass(self):
        guest = {key: f"local 3\nerrno 104 Connection reset by peer count {last}\n"
                      f"cid {cid} ports 1-{last} open 0\nexit 0"
                 for key, cid, last in [("host", 2, 65535), ("local", 1, 1024), ("hypervisor", 0, 1024)]}
        self.assertTrue(run.scans_reset(guest))
        for key, result in guest.items():
            for bad in [result.replace("exit 0", "exit 1"), result.replace("errno 104", "errno 24"),
                        result.replace("count ", "count 0"), result.replace("open 0", "open 1"),
                        "socket: failure\n" + result, ""]:
                self.assertFalse(run.scans_reset({**guest, key: bad}))

    def test_failed_or_inconclusive_gate_exits_unsuccessfully(self):
        with mock.patch("run.os.chdir"), mock.patch("run.sys.argv", ["run.py", "--live", "owner"]), \
                mock.patch("run.record_build"), \
                mock.patch("run.save") as save, mock.patch("run.gate_owner") as gate, mock.patch("builtins.print"):
            gate.return_value = dict(checks={"failed": False})
            with self.assertRaises(SystemExit) as failure:
                run.main()
            self.assertTrue(failure.exception.code)
            gate.side_effect = run.Inconclusive("unrelated VM")
            with self.assertRaises(SystemExit):
                run.main()
            save.assert_called_with(mock.ANY, "gate1", dict(status="INCONCLUSIVE", reason="unrelated VM", checks={}))

    def test_app_requires_all_jvm_entitlements_and_runtime(self):
        with mock.patch("run.signature", return_value=dict(adhoc=True, runtime=False)) as signature, \
                mock.patch("run.signed_entitlements", return_value=run.JVM_ENTITLEMENTS) as entitlements:
            with self.assertRaises(RuntimeError):
                run.check_app("app")
            signature.return_value = dict(adhoc=True, runtime=True)
            self.assertTrue(run.check_app("app")["runtime"])
            entitlements.return_value = {}
            with self.assertRaises(RuntimeError):
                run.check_app("app")

    def test_device_tree_difference(self):
        first = "/chosen/kaslr-seed 8 aa\n/memory/reg 16 bb\n/only-first 1 cc"
        second = "/chosen/kaslr-seed 8 dd\n/memory/reg 16 bb\n/only-second 1 ee"
        self.assertEqual(run.differing_properties(first, second),
                         ["/chosen/kaslr-seed", "/only-first", "/only-second"])

    def test_peak_sums_owner_and_vm_per_sample(self):
        samples = [(0, (10, 20), (100, 200)), (1, (5, 5), None), (2, None, (300, 50))]
        self.assertEqual(run.peak(samples), dict(residentBytes=300, footprintBytes=220, samples=3))
        self.assertEqual(run.peak([]), dict(residentBytes=0, footprintBytes=0, samples=0))

    def test_sample_clock_agrees_with_parent_process(self):
        trial = run.Run.__new__(run.Run)
        trial.samples = []
        trial.owner = trial.xpc = None
        trial.launched = float(subprocess.check_output([run.sys.executable, "-B", "-c",
            "import time; print(time.clock_gettime(time.CLOCK_MONOTONIC))"]))
        trial.sample()
        self.assertGreaterEqual(trial.samples[0][0], 0)
        self.assertLessEqual(trial.samples[0][0], (time.clock_gettime(time.CLOCK_MONOTONIC) - trial.launched) * 1000)

    def test_memory_coverage_excludes_unobserved_intervals(self):
        trial = mock.Mock(duration_ms=80, samples=[(1, None, None), (2, (4, 1), None), (7, (5, 2), (2, 4)),
                                                   (60, (5, 1), (6, 3)), (70, None, None)])
        report = run.memory(trial)
        self.assertEqual((report["firstSampleMs"], report["lastSampleMs"], report["runMs"]), (2, 60, 80))
        self.assertEqual((report["firstPairMs"], report["lastPairMs"], report["pairedSamples"]), (7, 60, 2))
        trial.samples = trial.samples[:2]
        with self.assertRaises(run.Inconclusive):
            run.memory(trial)

    def test_runner_recovery_cannot_mask_failed_parent_cleanup(self):
        with tempfile.TemporaryDirectory() as directory:
            trial = run.Run.__new__(run.Run)
            trial.scratch = Path(directory) / "scratch"
            trial.scratch.mkdir()
            trial.parent = mock.Mock()
            trial.keeper = None
            trial.kq = None
            trial.samples = []
            trial.launched = 0
            trial.wait_for = mock.Mock(return_value=dict(exit=0, scratchFileLeft=False))
            trial.find_vm = trial.check_inventory = trial.wait_for_exit = mock.Mock()
            with mock.patch("run.Run", return_value=trial), mock.patch("run.sampler"):
                completed, _, _ = run.complete()
            self.assertFalse(completed.parent_removed)
            self.assertTrue(completed.recovered)
            self.assertFalse(trial.scratch.exists())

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
