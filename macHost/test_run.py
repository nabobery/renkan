import errno
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import run


class ProbeChecks(unittest.TestCase):
    def test_live_evidence_requires_access_contrast_and_both_flags(self):
        event = json.loads((run.ROOT / "measurement.json").read_text())["event"]
        self.assertTrue(all(run.enforcement(event).values()))
        for key, value in [("flags", 0), ("read", False), ("parent", 1), ("sandbox", 0),
                           ("sandbox", -1), ("error", 0), ("error", errno.ENOENT)]:
            with self.subTest(key=key, value=value):
                self.assertFalse(all(run.enforcement({**event, key: value}).values()))

    def test_unregister_error_does_not_skip_cleanup(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "worker"
            path.mkdir()
            checks = {}
            with patch("run.subprocess.run") as unregister, patch("run.subprocess.check_output") as dump:
                unregister.return_value.returncode = 1
                dump.return_value = b""
                run.cleanup("Probe.app", (), [path], "probe.id", checks)
            self.assertFalse(path.exists())
            self.assertTrue(checks["LaunchServices entry absent"])

    def test_cleanup_denied_remains_a_failure(self):
        with tempfile.TemporaryDirectory() as root:
            checks = {}
            with patch("run.subprocess.run") as unregister, \
                    patch("run.subprocess.check_output", return_value=b"probe.id"), \
                    patch("run.shutil.rmtree", side_effect=PermissionError):
                unregister.return_value.returncode = 0
                with self.assertRaises(PermissionError):
                    run.cleanup("Probe.app", (), [Path(root)], "probe.id", checks)
            self.assertFalse(checks["LaunchServices entry absent"])
            self.assertFalse(checks["Container removed"])
