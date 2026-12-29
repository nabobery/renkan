"""Tests of check_library_upgrade.py. Run with: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import contextlib
import copy
import io
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import check_library_upgrade as checker

COPY_COLUMNS = ["id", "chapter_id", "manifest_revision_id", "state", "kept", "created_at", "account_token", "eligible_since"]
PAGE_COLUMNS = ["copy_id", "manifest_revision_id", "page_id", "byte_count", "stored_at"]


def library(version, copies, pages, progress):
    # One row in each other table the frozen version 23 library fills, which every snapshot here keeps unchanged.
    others = {name: {"columns": ["id"], "keys": ["id"], "rows": [[f"{name}1"]]}
              for name in checker.SEED_FILLED if name not in ("offline_copy", "offline_page", "reading_progress")}
    return {
        "user_version": version,
        "application_id": 0x524E4B4E,
        "schema": ["offline_copy strict=1: id TEXT", "offline_page strict=1: copy_id TEXT"],
        "integrity": ["ok"],
        "broken_references": [],
        "tables": {
            "offline_copy": {"columns": COPY_COLUMNS, "keys": ["id"], "rows": copies},
            "offline_page": {"columns": PAGE_COLUMNS, "keys": ["copy_id", "page_id"], "rows": pages},
            "reading_progress": {"columns": ["chapter_id", "page"], "keys": ["chapter_id"], "rows": progress},
            **others,
        },
    }


# The downloads of LibraryMigrationTest's version 23 library: a partial copy with a page, one without, one being deleted.
SEED = library(
    23,
    copies=[
        ["0f", "c41", "r41", "partial", 1, 7, "unknown", 77],
        ["2f", "c42a", "r42a", "partial", 0, 9, None, None],
        ["3f", "c42b", "r42b", "releasing", 0, 9, None, None],
    ],
    pages=[["0f", "r41", "p41", 3, 8], ["3f", "r42b", "p42b1", 3, 9]],
    progress=[["c41", 2]],
)

# What the app made of it when its window showed and none of the pages' files were there.
SETTLED = library(
    checker.current_version(),
    copies=[["0f", "c41", "r41", "partial", 1, 7, None, None], ["2f", "c42a", "r42a", "partial", 0, 9, None, None]],
    pages=[],
    progress=[["c41", 2]],
)


def run_main(*argv):
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        status = checker.main(["check_library_upgrade.py", *argv])
    return status, out.getvalue()


def without(state, edit):
    changed = copy.deepcopy(state)
    edit(changed)
    return changed


class UpgradedTest(unittest.TestCase):

    def run_upgraded(self, after, seed=SEED):
        with tempfile.TemporaryDirectory() as directory:
            paths = []
            for name, state in ("seed", seed), ("after", after), ("fresh", SETTLED):
                path = Path(directory, f"{name}.json")
                path.write_text(json.dumps(state), encoding="utf-8")
                paths.append(str(path))
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                status = checker.main(["check_library_upgrade.py", "upgraded", *paths])
            return status, out.getvalue()

    def changed(self, table, edit):
        after = copy.deepcopy(SETTLED)
        edit(after["tables"][table]["rows"])
        return after

    def test_accepts_downloads_settled_against_missing_pages(self):
        status, out = self.run_upgraded(SETTLED)
        self.assertEqual(0, status, out)

    def test_rejects_a_kept_download_that_stopped_being_kept(self):
        def unkeep(rows):
            rows[0][COPY_COLUMNS.index("kept")] = 0
        status, out = self.run_upgraded(self.changed("offline_copy", unkeep))
        self.assertEqual(1, status, out)
        self.assertIn("changed ['kept']", out)

    def test_rejects_a_download_moved_to_another_chapter(self):
        def move(rows):
            rows[1][COPY_COLUMNS.index("chapter_id")] = "c41"
        status, out = self.run_upgraded(self.changed("offline_copy", move))
        self.assertEqual(1, status, out)
        self.assertIn("changed ['chapter_id']", out)

    def test_rejects_a_download_that_appeared(self):
        status, out = self.run_upgraded(self.changed("offline_copy", lambda rows: rows.append(["4f", "c41", "r41", "partial", 0, 9, None, None])))
        self.assertEqual(1, status, out)
        self.assertIn("A row appeared in offline_copy", out)

    def test_rejects_a_kept_page_with_another_size(self):
        after = copy.deepcopy(SETTLED)
        after["tables"]["offline_page"]["rows"] = [["0f", "r41", "p41", 4, 8]]
        status, out = self.run_upgraded(after)
        self.assertEqual(1, status, out)
        self.assertIn("changed ['byte_count']", out)

    def test_rejects_an_empty_seed_from_a_zero_byte_fixture(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture, snapshot = Path(directory, "library-v23.db"), Path(directory, "seed.json")
            fixture.write_bytes(b"")
            status, out = run_main("snapshot", str(fixture), str(snapshot))
            self.assertEqual(0, status, out)
            status, out = self.run_upgraded(SETTLED, seed=json.loads(snapshot.read_text(encoding="utf-8")))
        self.assertEqual(1, status, out)
        self.assertIn("The seed has schema version 0, not 23", out)
        self.assertIn("The seed has application ID 0x0, not Renkan's", out)
        self.assertNotIn("upgraded from", out)

    def test_rejects_a_seed_at_the_current_schema_version(self):
        status, out = self.run_upgraded(SETTLED, seed=without(SEED, lambda seed: seed.update(user_version=checker.current_version())))
        self.assertEqual(1, status, out)
        self.assertIn(f"The seed has schema version {checker.current_version()}, not 23", out)

    def test_rejects_a_seed_that_fails_its_integrity_check(self):
        status, out = self.run_upgraded(SETTLED, seed=without(SEED, lambda seed: seed.update(integrity=["page 3 is never used"])))
        self.assertEqual(1, status, out)
        self.assertIn("The seed fails SQLite's integrity check", out)

    def test_rejects_a_seed_without_the_rows_of_a_table_the_fixture_fills(self):
        status, out = self.run_upgraded(SETTLED, seed=without(SEED, lambda seed: seed["tables"]["series"]["rows"].clear()))
        self.assertEqual(1, status, out)
        self.assertIn("The seed has no rows in ['series']", out)

    def test_rejects_a_seed_without_a_download_being_deleted(self):
        def keep_all(seed):
            seed["tables"]["offline_copy"]["rows"][2][COPY_COLUMNS.index("state")] = "partial"
        status, out = self.run_upgraded(SETTLED, seed=without(SEED, keep_all))
        self.assertEqual(1, status, out)
        self.assertIn("The seed has no download being deleted with a page", out)

    def test_rejects_a_seed_without_a_kept_download_that_has_no_pages(self):
        def drop(seed):
            del seed["tables"]["offline_copy"]["rows"][1]
        status, out = self.run_upgraded(SETTLED, seed=without(SEED, drop))
        self.assertEqual(1, status, out)
        self.assertIn("The seed has no kept download without pages", out)

    def test_rejects_a_lost_row_of_a_table_the_app_does_not_settle(self):
        status, out = self.run_upgraded(self.changed("reading_progress", lambda rows: rows.clear()))
        self.assertEqual(1, status, out)
        self.assertIn("Rows of reading_progress changed", out)


class SeedTest(unittest.TestCase):

    def run_seed(self, state):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory, "seed.json")
            path.write_text(json.dumps(state), encoding="utf-8")
            return run_main("seed", str(path))

    def test_accepts_the_frozen_library(self):
        status, out = self.run_seed(SEED)
        self.assertEqual(0, status, out)

    def test_rejects_a_library_without_downloads(self):
        status, out = self.run_seed(without(SEED, lambda seed: seed["tables"].pop("offline_page")))
        self.assertEqual(1, status, out)
        self.assertIn("The seed has no rows in ['offline_page']", out)
        self.assertIn("The seed has no kept download with a page", out)


KEPT = "0f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"
RELEASING = "3f1e2d3c-4b5a-4968-8776-a5b4c3d2e1f0"


class SettledTest(unittest.TestCase):
    """The state OfflineStore.reconcile leaves: no download being deleted, and a file of its size for every kept page."""

    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.data = Path(self.directory.name)
        self.db = self.data / "library.db"
        connection = sqlite3.connect(self.db)
        connection.executescript(
            f"""
            CREATE TABLE page (id TEXT PRIMARY KEY, ordinal INTEGER);
            CREATE TABLE offline_copy (id TEXT PRIMARY KEY, state TEXT);
            CREATE TABLE offline_page (copy_id TEXT, page_id TEXT, byte_count INTEGER);
            INSERT INTO page VALUES ('p41', 0), ('p42b1', 0);
            INSERT INTO offline_copy VALUES ('{KEPT}', 'partial'), ('{RELEASING}', 'releasing');
            INSERT INTO offline_page VALUES ('{KEPT}', 'p41', 3), ('{RELEASING}', 'p42b1', 3);
            """
        )
        connection.close()
        (self.data / "offline").mkdir()
        (self.data / "offline" / "owner.lock").write_bytes(b"")

    def tearDown(self):
        self.directory.cleanup()

    def execute(self, sql):
        connection = sqlite3.connect(self.db)
        connection.execute(sql)
        connection.commit()
        connection.close()

    def page_file(self, copy_id, ordinal, size):
        folder = self.data / "offline" / copy_id
        folder.mkdir(exist_ok=True)
        (folder / str(ordinal)).write_bytes(b"x" * size)

    def run_settled(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status = checker.main(["check_library_upgrade.py", "settled", str(self.db), str(self.data)])
        return status, out.getvalue()

    def forget_releasing(self):
        self.execute(f"DELETE FROM offline_page WHERE copy_id = '{RELEASING}'")
        self.execute(f"DELETE FROM offline_copy WHERE id = '{RELEASING}'")

    def test_waits_on_a_kept_page_without_its_file(self):
        self.forget_releasing()
        status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn(f"Page 0 of download {KEPT} has no file", out)

    def test_waits_on_a_download_being_deleted(self):
        self.page_file(KEPT, 0, 3)
        status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn(f"Download {RELEASING} is still being deleted", out)

    def test_waits_on_a_page_file_of_another_size(self):
        self.forget_releasing()
        self.page_file(KEPT, 0, 2)
        status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn("has 2 bytes, not 3", out)

    def test_waits_on_the_folder_of_a_forgotten_download(self):
        self.forget_releasing()
        self.page_file(KEPT, 0, 3)
        self.page_file(RELEASING, 0, 3)
        status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn(f"{RELEASING} in offline is not a kept download's folder", out)

    def test_accepts_kept_pages_with_their_files(self):
        self.forget_releasing()
        self.page_file(KEPT, 0, 3)
        status, out = self.run_settled()
        self.assertEqual(0, status, out)

    def test_waits_on_a_page_the_app_deletes_while_it_is_read(self):
        self.forget_releasing()
        self.page_file(KEPT, 0, 2)
        page = self.data / "offline" / KEPT / "0"
        real_stat, real_lstat = Path.stat, Path.lstat

        def vanished(original):
            def look(path, *args, **kwargs):
                if path == page:
                    raise FileNotFoundError(path)
                return original(path, *args, **kwargs)
            return look

        with mock.patch.object(Path, "stat", vanished(real_stat)), mock.patch.object(Path, "lstat", vanished(real_lstat)):
            status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn(f"Page 0 of download {KEPT} has no file", out)

    def test_waits_on_a_download_folder_the_app_deletes_while_it_is_read(self):
        self.forget_releasing()
        self.page_file(KEPT, 0, 3)
        folder = self.data / "offline" / KEPT
        real_iterdir = Path.iterdir

        def iterdir(path):
            if path == folder:
                raise FileNotFoundError(path)
            return real_iterdir(path)

        with mock.patch.object(Path, "iterdir", iterdir):
            status, out = self.run_settled()
        self.assertEqual(4, status, out)
        self.assertIn(f"{KEPT} in offline went away while it was read", out)

    def test_accepts_downloads_whose_missing_pages_were_dropped(self):
        self.forget_releasing()
        self.execute("DELETE FROM offline_page")
        status, out = self.run_settled()
        self.assertEqual(0, status, out)


class SnapshotTest(unittest.TestCase):

    def test_reads_a_library_without_changing_it(self):
        with tempfile.TemporaryDirectory() as directory:
            db, out = Path(directory, "library.db"), Path(directory, "library.json")
            connection = sqlite3.connect(db)
            connection.executescript(
                f"""
                CREATE TABLE series (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, cover BLOB) STRICT;
                INSERT INTO series VALUES ('s1', 'Café', x'00ff');
                PRAGMA application_id = {0x524E4B4E};
                PRAGMA user_version = 23;
                """
            )
            connection.close()
            before = db.read_bytes()
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(0, checker.main(["check_library_upgrade.py", "snapshot", str(db), str(out)]))
            state = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(before, db.read_bytes())
            self.assertEqual(23, state["user_version"])
            self.assertEqual(["ok"], state["integrity"])
            self.assertEqual({"columns": ["id", "title", "cover"], "keys": ["id"], "rows": [["s1", "Café", {"blob": "00ff"}]]}, state["tables"]["series"])


if __name__ == "__main__":
    unittest.main()
