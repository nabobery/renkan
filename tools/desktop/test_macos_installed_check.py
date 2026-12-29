import contextlib
import fcntl
import io
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import macos_installed_check as helper  # noqa: E402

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
        (self.data / "link").symlink_to("library.db")
        self.assertEqual(helper.manifest(self.data), helper.manifest(self.data))
        self.assertEqual(4, len(helper.manifest(self.data)))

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


if __name__ == "__main__":
    unittest.main()
