import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import macos_installed_check as helper  # noqa: E402

HOLD = """
import fcntl, sys
file = open(sys.argv[1], "r+b")
fcntl.lockf(file, fcntl.LOCK_EX)
print("held", flush=True)
sys.stdin.read()
"""


class HeldTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.lock = Path(self.folder.name) / "owner.lock"
        self.lock.write_bytes(b"")

    def tearDown(self):
        self.folder.cleanup()

    def test_a_lock_no_process_holds_is_free(self):
        self.assertFalse(helper.held(self.lock))

    def test_a_lock_another_process_holds_is_held_until_it_ends(self):
        holder = subprocess.Popen([sys.executable, "-c", HOLD, str(self.lock)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        try:
            self.assertEqual("held", holder.stdout.readline().strip())
            self.assertTrue(helper.held(self.lock))
        finally:
            holder.communicate("")
        self.assertFalse(helper.held(self.lock))

    def test_a_missing_lock_is_an_error_not_free(self):
        self.assertEqual(2, helper.main(["helper", "held", str(self.lock.with_name("missing.lock"))]))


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


if __name__ == "__main__":
    unittest.main()
