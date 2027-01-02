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

    @staticmethod
    def binds_peer_to_token(owner):
        """Whether attribute() reads the peer's process record between two checks of the peer's audit token."""
        body = owner[owner.index("func attribute("):owner.index("func badArguments(")]
        checks = [match.start() for match in re.finditer(r"pathOf\(token\)", body)]
        record = body.find("processRecord(pid)")
        return ("proc_pidpath_audittoken(&token" in owner and len(checks) == 2 and checks[0] < record < checks[1]
                and body.index("return .service") > checks[1])

    def test_owner_reads_the_peer_record_between_two_audit_token_checks(self):
        self.assertTrue(self.binds_peer_to_token((run.ROOT / "owner/Owner.swift").read_text()))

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
        return [{"event": "attributed", "vm": pid, "vmStartSec": sec, "vmStartUsec": usec, "vmPidVersion": 7}]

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

    def test_a_report_without_the_pid_version_is_inconclusive(self):
        current = lambda pid: ("owner", 42) if pid == 20 else self.VM
        events = [{key: value for key, value in self.named()[0].items() if key != "vmPidVersion"}]
        with self.assertRaisesRegex(run.Inconclusive, "PID version"):
            self.attribute({}, events, current)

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

    def test_unnamed_vm_rule_counts_every_vm_missing_from_the_inventory_before_the_run(self):
        self.trial.before = {(10, (999, 0, 0, 0))}
        self.trial.others = {(20, (998, 0, 0, 0))}
        # A VM whose start reads earlier than the run, as after a backward clock step, still counts.
        inventory = {(10, (999, 0, 0, 0)): 1, (20, (998, 0, 0, 0)): 1, (30, (900, 0, 0, 0)): 1, (10, (1000, 0, 0, 0)): 1}
        with mock.patch("run.xpc_processes", return_value=inventory):
            self.assertEqual(run.new_vms(self.trial), [10, 30])
        with mock.patch("run.xpc_processes", return_value={(10, (999, 0, 0, 0)): 1}):
            self.assertEqual(run.new_vms(self.trial), [])

    KILLED = [{"event": "launched", "owner": 20}, {"event": "done", "owner": 20, "exit": -run.signal.SIGKILL}]

    def early(self, events_at_kill, events_after, inventories, records=KILLED):
        self.trial.parent.pid = 99
        self.trial.parent.wait.return_value = 0
        self.trial.scratch = None
        self.trial.wait_for = mock.Mock(return_value={"launched": 0})
        self.trial.records = list(records)
        self.trial.drain = mock.Mock()
        self.trial.cleanup = mock.Mock()
        events = iter([events_at_kill, events_at_kill, *([events_after] * 10)])
        self.trial.events = lambda: next(events)
        with mock.patch("run.Run", return_value=self.trial), mock.patch("run.os.kill") as kill, \
                mock.patch("run.xpc_processes", side_effect=inventories), mock.patch("run.time.sleep"):
            return run.early_death("early"), kill

    def test_early_death_has_the_owning_parent_end_its_child(self):
        started = [{"event": "started"}]
        trial, kill = self.early(started, started, [{(30, 1): 1}, {}])
        kill.assert_called_once_with(99, run.signal.SIGUSR2)
        self.assertTrue(trial["ownerKilled"])
        self.assertTrue(run.early_death_passed(trial))

    def test_early_death_requires_an_unnamed_candidate_through_termination(self):
        started = [{"event": "started"}]
        named = started + [{"event": "attributed", "vm": 30}]
        passing = dict(refused=False, namedBeforeKill=False, namedThroughEnd=False, candidatesAtKill=1, confirmedMs=1.0,
                       ownerKilled=True)
        self.assertTrue(run.early_death_passed(passing))
        for change in [dict(namedBeforeKill=True), dict(namedThroughEnd=True), dict(candidatesAtKill=0),
                       dict(refused=True, confirmedMs=None), dict(confirmedMs=None), dict(confirmedMs=5000.0),
                       dict(confirmedMs=5001), dict(ownerKilled=False)]:
            self.assertFalse(run.early_death_passed({**passing, **change}), change)
        trial, _ = self.early(started, named, [{(30, 1): 1}, {}])
        self.assertTrue(trial["namedThroughEnd"])
        self.assertFalse(run.early_death_passed(trial))
        trial, _ = self.early(started, started, [{}, {}])
        self.assertEqual(trial["candidatesAtKill"], 0)
        self.assertFalse(run.early_death_passed(trial))

    def test_early_death_confirmed_only_by_an_inventory_that_ended_past_the_deadline_is_refused(self):
        started = [{"event": "started"}]
        clock = [0.0]

        def inventory():
            calls.append(None)
            if len(calls) == 2:
                clock[0] += 6
                return {}
            return {(30, 1): 1}

        calls = []
        with mock.patch("run.time.monotonic", side_effect=lambda: clock[0]):
            with mock.patch("run.xpc_processes", side_effect=inventory):
                self.trial.parent.pid = 99
                self.trial.parent.wait.return_value = 0
                self.trial.scratch = None
                self.trial.wait_for = mock.Mock(return_value={"launched": 0})
                self.trial.records = list(self.KILLED)
                self.trial.drain = self.trial.cleanup = mock.Mock()
                self.trial.events = lambda: started
                with mock.patch("run.Run", return_value=self.trial), mock.patch("run.os.kill"), \
                        mock.patch("run.time.sleep"):
                    trial = run.early_death("early")
        self.assertIsNone(trial["confirmedMs"])
        self.assertFalse(run.early_death_passed(trial))

    DECOY_VM = 77

    def decoy_window(self, setup_seconds, inventories):
        """Runs the decoy-window trial with a decoy whose setup takes [setup_seconds] and the given inventories."""
        clock = [0.0]
        decoy = mock.Mock(xpc=self.DECOY_VM)

        def setup(label, **settings):
            clock[0] += setup_seconds
            return decoy

        def inventory():
            clock[0] += 0.01
            return next(inventories)

        self.trial.parent.pid = 99
        self.trial.parent.wait.return_value = 0
        self.trial.scratch = None
        self.trial.wait_for = mock.Mock(return_value={"launched": 0})
        self.trial.records = list(self.KILLED)
        self.trial.drain = self.trial.cleanup = mock.Mock()
        self.trial.events = lambda: [{"event": "started"}]
        with mock.patch("run.time.monotonic", side_effect=lambda: clock[0]), \
                mock.patch("run.xpc_processes", side_effect=inventory), mock.patch("run.Run", return_value=self.trial), \
                mock.patch("run.os.kill"), mock.patch("run.time.sleep"), \
                mock.patch("run.blocked_run", side_effect=setup), mock.patch("run.end_blocked"), \
                mock.patch("run.untouched", return_value=True):
            return run.early_death("earlyd", decoy_after=True)

    def test_a_decoy_window_credits_the_refusal_only_to_a_timely_inventory_that_named_the_decoy(self):
        candidate, decoy = {(30, 1): 1}, {(self.DECOY_VM, 2): 1}
        both = {**candidate, **decoy}
        # Every inventory in the window names the decoy, and once the decoy ends one clears.
        trial = self.decoy_window(0.5, iter([candidate] + [both] * 460 + [{}] * 10))
        self.assertTrue(trial["decoyNamedInWindow"])
        self.assertIs(run.decoy_window_passed(trial), True)
        # A setup that took the whole window leaves no timely inventory: the trial is inconclusive, not refused.
        trial = self.decoy_window(5.0, iter([candidate] + [both] * 460 + [{}] * 10))
        self.assertEqual(trial["decoyInventories"], 0)
        self.assertIsNone(run.decoy_window_passed(trial))
        trial = self.decoy_window(6.0, iter([candidate] + [both] * 460 + [{}] * 10))
        self.assertIsNone(run.decoy_window_passed(trial))
        # Timely inventories that saw only the killed run's own candidate, never the decoy, credit nothing.
        trial = self.decoy_window(0.5, iter([candidate] * 1000 + [{}] * 10))
        self.assertFalse(trial["decoyNamedInWindow"])
        self.assertIs(run.decoy_window_passed(trial), False)
        passing = self.decoy_window(0.5, iter([candidate] + [both] * 460 + [{}] * 10))
        for change in [dict(decoyNamedInWindow=False), dict(decoyInventories=0, decoyNamedInWindow=False),
                       dict(refused=False), dict(decoyUntouched=False), dict(clearedAfterDecoyEnded=False),
                       dict(ownerKilled=False), dict(candidatesAtKill=0)]:
            with self.subTest(change=change):
                self.assertIsNot(run.decoy_window_passed({**passing, **change}), True)

    def test_early_death_needs_the_parents_terminal_record_of_its_owners_sigkill(self):
        started = [{"event": "started"}]
        launched = {"event": "launched", "owner": 20}
        for records in [[launched], [launched, {"event": "done", "owner": 20, "exit": 0}],
                        [launched, {"event": "done", "owner": 20, "exit": -run.signal.SIGTERM}],
                        [launched, {"event": "done", "owner": 21, "exit": -run.signal.SIGKILL}],
                        [launched, {"event": "done", "owner": 20}],
                        [launched, {"event": "done", "owner": 20, "exit": -run.signal.SIGKILL}, {"event": "eof"}]]:
            with self.subTest(records=records):
                trial, _ = self.early(started, started, [{(30, 1): 1}, {}], records=records)
                self.assertIsNotNone(trial["confirmedMs"])
                self.assertFalse(trial["ownerKilled"])
                self.assertFalse(run.early_death_passed(trial))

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

    ADAPTER_HASHES = {"owner": "o", "kernel": "k", "root": "r"}
    ADAPTER_SOURCES = {"shared/src/jvmMain/kotlin/app/renkan/source/MacGuestLauncher.kt": "adapter",
                       "shared/src/jvmTest/kotlin/app/renkan/source/MacGuestLiveTest.kt": "test"}
    ADAPTER_EXPECTED = dict(hashes=ADAPTER_HASHES, sources=ADAPTER_SOURCES, invocation="nonce", macOS="26.5.2",
                            arch="aarch64")
    ADAPTER_TRIALS = {
        "gracefulEnd": dict(helloMs=230, endConfirmedMs=4, confirmed=True),
        "appKilled": dict(recoveredMs=22, scratchFileLeftBeforeRecovery=False, confirmed=True),
        "appAndOwnerKilled": dict(recoveredMs=18, scratchFileLeftBeforeRecovery=True, confirmed=True),
        "ownerSurvivedRestart": dict(recoveredMs=30, ownerRunningAtRestart=True, ownerGone=True, vmGone=True,
                                     secondRecordKept=True),
        "ownerOutlivedParent": dict(signalsConfirmed=True, refused=True, recordKept=True, ownerRanOn=True,
                                    recoveredAfterResume=True, recoveredMs=40),
    }

    def adapter_cases(self, **changes):
        cases = [dict(case=name, hashes=self.ADAPTER_HASHES, sources=self.ADAPTER_SOURCES, invocation="nonce",
                      macOS="26.5.2", arch="aarch64", trials=[dict(trial)] * 5)
                 for name, trial in self.ADAPTER_TRIALS.items()]
        for key, value in changes.items():
            cases[0][key] = value
        return cases

    def test_adapter_results_pass_only_for_this_build_adapter_host_and_invocation(self):
        result = run.adapter_result(self.adapter_cases(), self.ADAPTER_EXPECTED)
        self.assertTrue(result["checks"])
        self.assertTrue(all(result["checks"].values()))
        self.assertEqual(result["macOS"], "26.5.2")
        for change in [dict(hashes={**self.ADAPTER_HASHES, "owner": "other"}),
                       dict(sources={**self.ADAPTER_SOURCES, next(iter(self.ADAPTER_SOURCES)): "edited"}),
                       dict(invocation="earlier"), dict(macOS="26.6"), dict(arch="x86_64")]:
            with self.subTest(change=change), self.assertRaises(run.Inconclusive):
                run.adapter_result(self.adapter_cases(**change), self.ADAPTER_EXPECTED)

    def test_adapter_results_need_exactly_five_valid_trials_of_each_case_once(self):
        cases = self.adapter_cases()
        for broken in [cases + [cases[0]], cases[1:], self.adapter_cases(trials=[]),
                       self.adapter_cases(trials=cases[0]["trials"][:4]),
                       self.adapter_cases(trials=cases[0]["trials"] * 2),
                       self.adapter_cases(trials=[{}] * 5),
                       self.adapter_cases(trials=[dict(helloMs=230, endConfirmedMs=4, confirmed="yes")] * 5),
                       self.adapter_cases(case="unknown")]:
            with self.subTest(cases=[(case["case"], len(case["trials"])) for case in broken]), \
                    self.assertRaises(run.Inconclusive):
                run.adapter_result(broken, self.ADAPTER_EXPECTED)

    def test_an_owner_not_reconfirmed_around_its_signals_makes_the_adapter_gate_inconclusive(self):
        cases = [dict(case) for case in self.adapter_cases()]
        unconfirmed = dict(signalsConfirmed=False, refused=False, recordKept=False, ownerRanOn=False,
                           recoveredAfterResume=False, recoveredMs=0)
        cases[4]["trials"] = [cases[4]["trials"][0]] * 4 + [unconfirmed]
        with self.assertRaises(run.Inconclusive):
            run.adapter_result(cases, self.ADAPTER_EXPECTED)

    def test_a_failed_adapter_trial_fails_its_check(self):
        cases = self.adapter_cases()
        for index, change in [(3, dict(secondRecordKept=False)), (3, dict(ownerRunningAtRestart=False)),
                              (4, dict(refused=False)), (4, dict(recordKept=False)), (4, dict(ownerRanOn=False)),
                              (4, dict(recoveredAfterResume=False))]:
            with self.subTest(change=change):
                broken = [dict(case) for case in cases]
                broken[index]["trials"] = [dict(cases[index]["trials"][0], **change)] * 5
                result = run.adapter_result(broken, self.ADAPTER_EXPECTED)
                self.assertFalse(all(result["checks"].values()))

    def test_adapter_gate_goes_stale_when_the_adapter_or_its_test_changes(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.os.chdir"), \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), \
                mock.patch("run.sys.argv", ["run.py"]), mock.patch("sys.stdout", new_callable=io.StringIO) as output, \
                mock.patch("run.build_inputs", return_value={"guest/Probe.java": "measured"}), \
                mock.patch("run.gate_inputs", return_value={"MacGuestLauncher.kt": "measured"}) as inputs:
            data = dict(host="mac", owner={"cdhash": "o"}, guestBuilds={}, buildInputs={"guest/Probe.java": "measured"})
            run.MEASUREMENT.write_text(json.dumps(data))
            run.save(data, "gate11adapter", dict(checks={"passed": True}))
            run.main()
            self.assertIn("gate11adapter: PASS", output.getvalue())
            inputs.return_value = {"MacGuestLauncher.kt": "edited"}
            output.truncate(0)
            run.main()
            self.assertIn("gate11adapter STALE", output.getvalue())
            self.assertNotIn("PASS", output.getvalue())

    def test_adapter_gate_runs_one_fresh_invocation(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.LIVE", Path(directory) / "live"), \
                mock.patch("run.subprocess.run") as gradle, mock.patch("run.artifacts", return_value=self.ADAPTER_HASHES), \
                mock.patch("run.adapter_sources", return_value=self.ADAPTER_SOURCES), \
                mock.patch("run.host_version", return_value=("26.5.2", "aarch64")):
            run.LIVE.mkdir()
            (run.LIVE / "gracefulEnd.json").write_text(json.dumps(self.adapter_cases()[0]))

            def write(command, **kwargs):
                self.assertFalse(any(run.LIVE.iterdir()), "results of an earlier run were left in place")
                invocation = next(arg for arg in command if str(arg).startswith("-Prenkan.macGuestRun=")).split("=", 1)[1]
                for case in self.adapter_cases():
                    (run.LIVE / f"{case['case']}.json").write_text(json.dumps(dict(case, invocation=invocation)))
                return mock.Mock(returncode=0)

            gradle.side_effect = lambda command, **kwargs: mock.Mock(returncode=0)
            with self.assertRaises(run.Inconclusive):
                run.gate_adapter()
            gradle.side_effect = write
            result = run.gate_adapter()
            self.assertTrue(all(result["checks"].values()))
            invocations = {next(a for a in call.args[0] if str(a).startswith("-Prenkan.macGuestRun="))
                           for call in gradle.call_args_list}
            self.assertEqual(len(invocations), 2)

    ROOT = "/private/tmp/tcc/mnt/root.img"
    DRIVE_ROOT = "/Volumes/Spare/renkan-tcc-probe/root.img"
    IMAGE = dict(kind="diskImage", root=ROOT, properties={"Removable": True, "VirtualOrPhysical": "Virtual"})
    DRIVE = dict(kind="drive", root=DRIVE_ROOT, properties={"Removable": True, "BusProtocol": "USB"})

    def tcc(self, control, outcome):
        events = [outcome] if outcome else []
        return dict(controlErrno=control, host=1, owner=2), events

    def denied(self, path):
        return {"event": "start-failed", "error": f"Error Domain=VZErrorDomain Code=2 UserInfo={{NSFilePath={path}, "
                                                  "NSUnderlyingError=Error Domain=NSPOSIXErrorDomain Code=1 "
                                                  "\"Operation not permitted\"}"}

    def gate10(self, allow, deny):
        with mock.patch("run.tcc_trial", return_value=allow):
            first = run.gate_tcc("allow")
        with mock.patch("run.tcc_trial", return_value=deny):
            return run.gate_tcc("deny", first)

    def test_tcc_denial_must_name_the_tested_root_image_alone(self):
        self.assertEqual(run.classify_tcc(*self.tcc(1, self.denied(self.ROOT)), root=self.ROOT)["vm"], "vzDenied")
        for error in [self.denied("/private/tmp/runs/run-1/scratch.img"), self.denied(self.DRIVE_ROOT),
                      {"event": "start-failed", "error": "NSPOSIXErrorDomain Code=1 Operation not permitted"},
                      {"event": "start-failed", "error": f"{self.ROOT} and /private/tmp/runs/run-1/scratch.img: "
                                                         "Operation not permitted"}]:
            with self.subTest(error=error):
                self.assertEqual(run.classify_tcc(*self.tcc(1, error), root=self.ROOT)["vm"], "inconclusive")

    def test_tcc_denial_is_credited_only_to_an_exact_reference_to_the_root_alone(self):
        def denial(reference):
            return f"Error Domain=VZErrorDomain Code=2 UserInfo={{NSFilePath={reference}, NSUnderlyingError=Error " \
                   "Domain=NSPOSIXErrorDomain Code=1 \"Operation not permitted\"}"

        for reference in [self.ROOT, f"file://{self.ROOT}", f"file://localhost{self.ROOT}", f"'{self.ROOT}'"]:
            with self.subTest(reference=reference):
                self.assertTrue(run.denies_root(denial(reference), self.ROOT))
        spaced = "/Volumes/Spare Drive/renkan-tcc-probe/root.img"
        self.assertTrue(run.denies_root(denial("file:///Volumes/Spare%20Drive/renkan-tcc-probe/root.img"), spaced))
        self.assertTrue(run.denies_root(denial(spaced), spaced))
        for error in [denial(self.ROOT + ".backup"), denial(self.ROOT + "2"), denial(f"file://{self.ROOT}.backup"),
                      denial(f"/other{self.ROOT}"), denial(f"file:///other{self.ROOT}"),
                      denial(f"{self.ROOT}, Image"), denial(f"{self.ROOT}, NSURL=file:///private/tmp/tcc/Image"),
                      denial(f"{self.ROOT}, root.img"), denial(f"{self.ROOT}, scratch.img"),
                      denial(f"{self.ROOT}, file://{self.ROOT}.backup"), denial("root.img"),
                      f"{self.ROOT}: Operation not permitted, other: Image",
                      "Error Domain=VZErrorDomain Code=2 \"Operation not permitted\""]:
            with self.subTest(error=error):
                self.assertFalse(run.denies_root(error, self.ROOT))

    def test_tcc_decisions_on_different_volumes_settle_nothing(self):
        booted = {"event": "attributed", "vm": 3}
        # An allowed disk-image trial beside a denied drive trial whose only EPERM names the scratch disk.
        result = self.gate10((*self.tcc(0, booted), self.IMAGE),
                             (*self.tcc(1, {"event": "start-failed",
                                            "error": "/private/tmp/runs/run-1/scratch.img: Operation not permitted"}),
                              self.DRIVE))
        self.assertIsNone(result["vzUsesAppGrant"])
        self.assertFalse(all(result["checks"].values()))
        self.assertEqual(result["status"], "INCONCLUSIVE")
        for allow, deny in [(self.IMAGE, self.DRIVE), (self.IMAGE, dict(self.IMAGE, root=self.DRIVE_ROOT)),
                            (self.IMAGE, dict(self.IMAGE, properties={"Removable": False}))]:
            with self.subTest(allow=allow, deny=deny):
                result = self.gate10((*self.tcc(0, booted), allow), (*self.tcc(1, self.denied(deny["root"])), deny))
                self.assertIsNone(result["vzUsesAppGrant"])
                self.assertFalse(all(result["checks"].values()))
        result = self.gate10((*self.tcc(0, booted), self.DRIVE), (*self.tcc(1, self.denied(self.DRIVE_ROOT)), self.DRIVE))
        self.assertTrue(all(result["checks"].values()))
        self.assertTrue(result["vzUsesAppGrant"])
        result = self.gate10((*self.tcc(0, booted), self.IMAGE), (*self.tcc(1, booted), self.IMAGE))
        self.assertTrue(all(result["checks"].values()))
        self.assertIs(result["vzUsesAppGrant"], False)

    def test_tcc_outcomes_need_evidence_specific_to_a_denial(self):
        booted = {"event": "attributed", "vm": 3}
        denied = self.denied(self.ROOT)
        unrelated = {"event": "start-failed", "error": "Error Domain=VZErrorDomain Code=1 \"Internal error\""}
        attachment = {"event": "invalid", "error": "Error Domain=NSCocoaErrorDomain Code=257"}
        self.assertEqual(run.classify_tcc(*self.tcc(0, booted), root=self.ROOT), dict(control="allowed", vm="booted"))
        self.assertEqual(run.classify_tcc(*self.tcc(1, denied), root=self.ROOT), dict(control="denied", vm="vzDenied"))
        self.assertEqual(run.classify_tcc(*self.tcc(1, unrelated), root=self.ROOT)["vm"], "inconclusive")
        self.assertEqual(run.classify_tcc(*self.tcc(1, attachment), root=self.ROOT)["vm"], "ownerAttachmentFailed")
        self.assertEqual(run.classify_tcc(*self.tcc(1, None), root=self.ROOT)["vm"], "inconclusive")
        self.assertEqual(run.classify_tcc(*self.tcc(2, booted), root=self.ROOT)["control"], "inconclusive")
        self.assertTrue(run.tcc_conclusive("allow", dict(control="allowed", vm="booted")))
        self.assertTrue(run.tcc_conclusive("deny", dict(control="denied", vm="vzDenied")))
        self.assertTrue(run.tcc_conclusive("deny", dict(control="denied", vm="booted")))
        for decision, classified in [("allow", dict(control="denied", vm="vzDenied")),
                                     ("deny", dict(control="denied", vm="ownerAttachmentFailed")),
                                     ("deny", dict(control="denied", vm="inconclusive")),
                                     ("deny", dict(control="allowed", vm="booted")),
                                     ("allow", dict(control="allowed", vm="inconclusive"))]:
            self.assertFalse(run.tcc_conclusive(decision, classified), (decision, classified))

    def test_tcc_disk_image_must_mount_directly_under_volumes(self):
        def attached(*points):
            return {"system-entities": [{"dev-entry": "/dev/disk9"}] + [{"mount-point": p} for p in points]}

        self.assertEqual(run.volumes_mount(attached("/Volumes/RenkanTCCProbe")), Path("/Volumes/RenkanTCCProbe"))
        self.assertEqual(run.volumes_mount(attached("/Volumes/RenkanTCCProbe 1")), Path("/Volumes/RenkanTCCProbe 1"))
        for entities in [attached(), attached("/private/tmp/tcc/mnt"), attached("/Volumes/a/b"),
                         attached("/Volumes/RenkanTCCProbe", "/Volumes/Other"), {}]:
            with self.subTest(entities=entities):
                with self.assertRaises(run.Inconclusive):
                    run.volumes_mount(entities)

    def test_tcc_keeps_both_decisions(self):
        booted = {"event": "attributed", "vm": 3}
        denied = self.denied(self.ROOT)
        with tempfile.TemporaryDirectory() as directory, mock.patch("run.os.chdir"), \
                mock.patch("run.MEASUREMENT", Path(directory) / "measurement.json"), mock.patch("builtins.print"), \
                mock.patch("run.host", return_value="mac"), mock.patch("run.build_owner", return_value={"cdhash": "o"}), \
                mock.patch("run.stage_assets", return_value={}), mock.patch("run.tcc_trial") as trial:
            trial.return_value = (*self.tcc(0, booted), self.IMAGE)
            with mock.patch("run.sys.argv", ["run.py", "--live", "tcc", "--tcc-decision", "allow"]), \
                    self.assertRaises(SystemExit):
                run.main()
            trial.return_value = (*self.tcc(1, denied), self.IMAGE)
            with mock.patch("run.sys.argv", ["run.py", "--live", "tcc", "--tcc-decision", "deny"]):
                run.main()
            recorded = json.loads(run.MEASUREMENT.read_text())["gate10tcc"]
            self.assertEqual(set(recorded["decisions"]), {"allow", "deny"})
            self.assertTrue(all(recorded["checks"].values()))
            self.assertTrue(recorded["vzUsesAppGrant"])
            with mock.patch("run.sys.argv", ["run.py", "--live", "tcc"]), self.assertRaises(SystemExit), \
                    mock.patch("sys.stderr"):
                run.main()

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
