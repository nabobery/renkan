import contextlib
import fcntl
import io
import os
import shutil
import signal
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import macos_installed_check as helper  # noqa: E402

SCRIPT = Path(__file__).resolve().parent / "macos-installed-check.sh"

# Stands in for Gradle: kills the tee that keeps the script's log, waits until it is gone, and fails the build.
DROP_LOG = """#!/bin/bash
pkill -f "^tee $WORK/run.log\\$"
for _ in $(seq 50); do
    pgrep -f "^tee $WORK/run.log\\$" >/dev/null || exit 1
    sleep 0.1
done
exit 1
"""

HOLD = """
import fcntl, sys
file = open(sys.argv[1], "r+b")
fcntl.lockf(file, fcntl.LOCK_EX)
print("held", flush=True)
sys.stdin.read()
"""


class HolderTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.lock = Path(self.folder.name) / "owner.lock"
        self.lock.write_bytes(b"")

    def tearDown(self):
        self.folder.cleanup()

    def hold(self):
        holder = subprocess.Popen([sys.executable, "-c", HOLD, str(self.lock)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.addCleanup(holder.wait)
        self.addCleanup(holder.stdin.close)
        self.addCleanup(holder.stdout.close)
        self.assertEqual("held", holder.stdout.readline().strip())
        return holder

    def test_a_lock_no_process_holds_has_no_holder(self):
        self.assertIsNone(helper.holder(self.lock))

    def test_names_the_process_that_holds_a_lock_until_it_ends(self):
        holder = self.hold()
        self.assertEqual(holder.pid, helper.holder(self.lock))
        holder.stdin.close()
        holder.wait()
        self.assertIsNone(helper.holder(self.lock))

    def test_names_another_process_rather_than_reporting_any_holder(self):
        first = self.hold()
        second = subprocess.Popen([sys.executable, "-c", "import sys; sys.stdin.read()"], stdin=subprocess.PIPE)
        self.addCleanup(second.wait)
        self.addCleanup(second.stdin.close)
        found = helper.holder(self.lock)
        self.assertEqual(first.pid, found)
        self.assertNotEqual(second.pid, found)

    def test_asks_without_taking_a_lock(self):
        commands = []
        real_fcntl = fcntl.fcntl

        def only_ask(fd, command, *args):
            commands.append(command)
            return real_fcntl(fd, command, *args)

        refuse = mock.Mock(side_effect=AssertionError("took a lock"))
        with mock.patch.object(fcntl, "fcntl", only_ask), mock.patch.object(fcntl, "lockf", refuse), mock.patch.object(fcntl, "flock", refuse):
            self.hold()
            self.assertIsNotNone(helper.holder(self.lock))
        self.assertEqual([fcntl.F_GETLK], commands)

    def test_prints_none_for_a_free_lock(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.assertEqual(0, helper.main(["helper", "holder", str(self.lock)]))
        self.assertEqual("none", out.getvalue().strip())

    def test_a_missing_lock_is_an_error_not_free(self):
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(2, helper.main(["helper", "holder", str(self.lock.with_name("missing.lock"))]))


class CopyRunningTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.db = Path(self.folder.name) / "library.db"
        self.out = Path(self.folder.name) / "copy.db"
        connection = sqlite3.connect(self.db)
        connection.execute("CREATE TABLE t (x)")
        connection.execute("INSERT INTO t VALUES (1)")
        connection.commit()
        connection.close()

    def tearDown(self):
        self.folder.cleanup()

    def test_a_quiet_library_copies_whole(self):
        self.assertEqual(0, helper.main(["helper", "copy-running", str(self.db), str(self.out)]))
        self.assertEqual(self.db.read_bytes(), self.out.read_bytes())

    def test_a_library_with_a_journal_is_copied_again_later(self):
        Path(f"{self.db}-journal").write_bytes(b"x")
        self.assertEqual(3, helper.main(["helper", "copy-running", str(self.db), str(self.out)]))

    def test_a_library_in_wal_mode_is_refused(self):
        Path(f"{self.db}-wal").write_bytes(b"x")
        self.assertEqual(2, helper.main(["helper", "copy-running", str(self.db), str(self.out)]))


class ManifestTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.data = Path(self.folder.name) / "Renkan"

    def tearDown(self):
        self.folder.cleanup()

    def test_a_missing_folder_is_absent(self):
        self.assertEqual(["absent"], helper.manifest(self.data))

    def test_a_change_deep_inside_with_the_same_size_and_time_shows(self):
        page = self.data / "offline" / "copy" / "0"
        page.parent.mkdir(parents=True)
        page.write_bytes(b"abc")
        before = helper.manifest(self.data)
        times = page.stat()
        page.write_bytes(b"abd")
        os.utime(page, ns=(times.st_atime_ns, times.st_mtime_ns))
        self.assertNotEqual(before, helper.manifest(self.data))

    def test_a_new_empty_folder_deep_inside_shows(self):
        (self.data / "offline").mkdir(parents=True)
        before = helper.manifest(self.data)
        (self.data / "offline" / "copy").mkdir()
        self.assertNotEqual(before, helper.manifest(self.data))

    def test_an_untouched_folder_lists_the_same(self):
        (self.data / "offline").mkdir(parents=True)
        (self.data / "library.db").write_bytes(b"x")
        self.assertEqual(helper.manifest(self.data), helper.manifest(self.data))
        self.assertEqual(3, len(helper.manifest(self.data)))

    def test_a_link_inside_the_folder_is_refused(self):
        (self.data / "offline").mkdir(parents=True)
        elsewhere = Path(self.folder.name) / "library.db"
        elsewhere.write_bytes(b"x")
        (self.data / "library.db").symlink_to(elsewhere)
        with self.assertRaises(OSError) as refused:
            helper.manifest(self.data)
        self.assertIn(f"{self.data / 'library.db'} is a link to {elsewhere}", str(refused.exception))

    def test_a_folder_that_is_a_link_is_refused(self):
        elsewhere = Path(self.folder.name) / "elsewhere"
        elsewhere.mkdir()
        (elsewhere / "library.db").write_bytes(b"x")
        self.data.symlink_to(elsewhere)
        with self.assertRaises(OSError) as refused:
            helper.manifest(self.data)
        self.assertIn("is a link", str(refused.exception))
        err = io.StringIO()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(err):
            self.assertEqual(2, helper.main(["helper", "manifest", str(self.data)]))
        self.assertIn(f"{self.data} is a link to {elsewhere}", err.getvalue())

    def test_a_folder_under_a_linked_parent_lists_the_folder_the_link_leads_to(self):
        real = Path(self.folder.name) / "real-support"
        (real / "Renkan" / "offline").mkdir(parents=True)
        linked = Path(self.folder.name) / "support"
        linked.symlink_to(real)
        listed = helper.manifest(linked / "Renkan")
        self.assertEqual(helper.manifest(real / "Renkan"), listed)
        (real / "Renkan" / "library.db").write_bytes(b"x")
        self.assertNotEqual(listed, helper.manifest(linked / "Renkan"))


@unittest.skipUnless(sys.platform == "darwin", "the script runs on macOS")
class CleanupTest(unittest.TestCase):
    """Runs a copy of the script in a scratch checkout, with a scratch home and a stand-in for Gradle, so that it never
    builds or launches the app."""

    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        base = Path(self.folder.name).resolve()
        self.checkout = base / "checkout"
        (self.checkout / "tools" / "desktop").mkdir(parents=True)
        shutil.copy(SCRIPT, self.checkout / "tools" / "desktop" / SCRIPT.name)
        shutil.copy(SCRIPT.with_name("macos_installed_check.py"), self.checkout / "tools" / "desktop")
        self.work = self.checkout / "build" / "macos-installed-check"
        self.home = base / "home"
        self.home.mkdir()
        self.checker = base / "checker.py"
        self.checker.write_text("")
        self.gradle = base / "gradle.sh"
        self.gradle.write_text(DROP_LOG)
        self.gradle.chmod(0o755)

    def tearDown(self):
        self.folder.cleanup()

    def run_dropping_its_log(self, **options):
        env = {"PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "HOME": str(self.home), "WORK": str(self.work),
               "RENKAN_GRADLE": str(self.gradle), "RENKAN_LIBRARY_CHECKER": str(self.checker)}
        return subprocess.run(["/bin/bash", str(self.checkout / "tools" / "desktop" / SCRIPT.name)], env=env,
                              stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=60, **options)

    def test_compares_the_real_library_after_its_log_pipe_breaks_while_it_ignores_sigpipe(self):
        run = self.run_dropping_its_log(preexec_fn=lambda: signal.signal(signal.SIGPIPE, signal.SIG_IGN))
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertEqual("absent\n", (self.work / "real-after.txt").read_text())
        self.assertIn("FAILED: Packaging 1.0.0 failed", run.stderr)
        self.assertEqual(1, run.stderr.count("was absent before the run and still is"), run.stderr)

    def test_compares_the_real_library_after_its_log_pipe_breaks(self):
        run = self.run_dropping_its_log()
        self.assertEqual(1, run.returncode, run.stderr)
        self.assertEqual("absent\n", (self.work / "real-after.txt").read_text())
        self.assertIn("FAILED: Packaging 1.0.0 failed", run.stderr)
        self.assertEqual(1, run.stderr.count("was absent before the run and still is"), run.stderr)


if __name__ == "__main__":
    unittest.main()
