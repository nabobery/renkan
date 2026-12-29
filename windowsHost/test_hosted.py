import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock

import hosted


class HostedTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.report = Path(directory.name) / "results.md"
        self.suite = Mock(results=[])
        self.suite.launch.return_value = (0, "enclosing job=0\nresumed\nfresh=true\nreap 1 ms active=0 exit=0\n")
        self.suite.main.return_value = 0

    def test_refusal_stops_before_fixtures(self):
        self.suite.launch.return_value = (1, "enclosing job=1\nrefused: create suspended 5\n")
        self.assertEqual(hosted.run(self.suite, self.report), 1)
        self.suite.launch.assert_called_once_with("normal")
        self.suite.main.assert_not_called()
        report = self.report.read_text()
        self.assertIn("enclosing job=1", report)
        self.assertIn("refused: create suspended 5", report)
        self.assertIn("| LPAC startup | FAIL |", report)
        self.assertIn("| Suite | UNVERIFIED |", report)

    def test_incomplete_startup_is_not_a_pass(self):
        self.suite.launch.return_value = (0, "resumed\n")
        self.assertEqual(hosted.run(self.suite, self.report), 1)
        self.suite.main.assert_not_called()

    def test_unverified_does_not_fail_suite(self):
        self.suite.results = [("clipboard", "UNVERIFIED", "busy"), ("cleanup", "PASS", "0 mappings")]
        self.assertEqual(hosted.run(self.suite, self.report), 0)
        self.suite.main.assert_called_once_with()
        report = self.report.read_text()
        self.assertIn("| LPAC startup | PASS |", report)
        self.assertIn("| clipboard | UNVERIFIED | busy |", report)
        self.assertIn("| cleanup | PASS | 0 mappings |", report)

    def test_suite_failure_survives_reporting(self):
        self.suite.results = [("packages", "FAIL", "open | open\n<bad>")]
        self.suite.main.return_value = 1
        self.assertEqual(hosted.run(self.suite, self.report), 1)
        self.assertIn("| packages | FAIL | open &#124; open &lt;bad&gt; |", self.report.read_text())

    def test_exception_keeps_partial_results(self):
        self.suite.results = [("registry default", "PASS", "open -> win5 -> win5")]
        self.suite.main.side_effect = RuntimeError("cleanup failed")
        with self.assertRaises(RuntimeError):
            hosted.run(self.suite, self.report)
        report = self.report.read_text()
        self.assertIn("registry default", report)
        self.assertIn("| Suite | FAIL |", report)
        self.assertIn("cleanup failed", report)
