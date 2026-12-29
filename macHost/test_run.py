import errno
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import run


class ProbeChecks(unittest.TestCase):
    def test_jdk21_accepts_the_first_release_and_updates_only(self):
        for version in ("21", "21.0.5", "21.0.5+11"):
            self.assertTrue(run.is_jdk21(version), version)
        for version in ("17.0.12", "22", "210", "2"):
            self.assertFalse(run.is_jdk21(version), version)

    def test_requires_readable_parent_live_flags_and_denial(self):
        event = dict(parent=0, read=True, sandbox=1, error=errno.EPERM, flags=0x10000)
        self.assertTrue(all(run.enforcement(event).values()))
        for key, value in [("flags", 0), ("read", False), ("parent", 1), ("sandbox", 0),
                           ("sandbox", -1), ("error", 0), ("error", errno.ENOENT)]:
            with self.subTest(key=key, value=value):
                self.assertFalse(all(run.enforcement({**event, key: value}).values()))

    def test_only_data_contents_are_removed(self):
        run.BUILD.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=run.BUILD) as root:
            container = Path(root) / "app.renkan.test.machost.worker"
            data = container / "Data"
            (data / "Library").mkdir(parents=True)
            (data / "Library/marker").touch()
            (container / "metadata").touch()
            (data / "link").symlink_to(container)
            with patch.object(run, "CONTAINER", container):
                run.wipe()
                self.assertEqual(list(data.iterdir()), [])
                self.assertTrue((container / "metadata").is_file())
                data.rmdir()
                data.symlink_to(container)
                with self.assertRaises(RuntimeError):
                    run.wipe()
                self.assertTrue((container / "metadata").is_file())

    def test_entitlement_choice_needs_reply_and_removal_evidence(self):
        matrix = {0: False, 1: True, 2: False, 3: True}
        self.assertEqual(run.minimum(matrix), 1)
        self.assertIsNone(run.minimum({1: True}))
        self.assertIsNone(run.minimum({0: False, 1: None, 2: None, 3: True}))

    def test_no_child_means_no_descendant_evidence(self):
        self.assertIsNone(run.descendants([], set()))
        self.assertFalse(run.descendants([15], {15}))
        self.assertTrue(run.descendants([15], set()))

    def test_supervisor_requires_exclusive_group_with_direct_child(self):
        rows = [(301, 1, 301, "/worker"), (302, 301, 301, "/worker")]
        self.assertTrue(run.owns_group(rows, 301, 302, "/worker"))
        for invalid in (rows[:1], rows + [(303, 301, 301, "/worker")],
                        [rows[0], (302, 1, 301, "/worker")],
                        [rows[0], (302, 301, 333, "/worker")],
                        [rows[0], (302, 301, 301, "/other")]):
            self.assertFalse(run.owns_group(invalid, 301, 302, "/worker"))

    def test_apple_events_requires_a_live_target_and_explicit_denial(self):
        self.assertTrue(run.apple_denied(-1743, True))
        self.assertFalse(run.apple_denied(0, True))
        self.assertIsNone(run.apple_denied(-600, True))
        self.assertIsNone(run.apple_denied(-1744, True))
        self.assertIsNone(run.apple_denied(-1743, False))
