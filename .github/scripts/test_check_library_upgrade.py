"""Tests of check_library_upgrade.py. Run with: python3 -m unittest discover -s .github/scripts -p 'test_*.py'"""

import contextlib
import copy
import io
import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

import check_library_upgrade as checker

COPY_COLUMNS = ["id", "chapter_id", "manifest_revision_id", "state", "kept", "created_at", "account_token", "eligible_since"]
PAGE_COLUMNS = ["copy_id", "manifest_revision_id", "page_id", "byte_count", "stored_at"]


def library(version, copies, pages, progress):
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


class UpgradedTest(unittest.TestCase):

    def run_upgraded(self, after):
        with tempfile.TemporaryDirectory() as directory:
            paths = []
            for name, state in ("seed", SEED), ("after", after), ("fresh", SETTLED):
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

    def test_rejects_a_lost_row_of_a_table_the_app_does_not_settle(self):
        status, out = self.run_upgraded(self.changed("reading_progress", lambda rows: rows.clear()))
        self.assertEqual(1, status, out)
        self.assertIn("Rows of reading_progress changed", out)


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
