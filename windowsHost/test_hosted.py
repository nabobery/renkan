from contextlib import ExitStack
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import hosted
import suite


class HostedTest(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        self.report = Path(stack.enter_context(tempfile.TemporaryDirectory())) / "results.md"
        stack.enter_context(patch.object(suite, "results", []))
        stack.enter_context(patch.object(suite, "sys", platform="win32"))
        stack.enter_context(patch.object(suite, "clean", return_value=True))
        stack.enter_context(patch.object(suite, "profiles", return_value=set()))
        self.run_suite = stack.enter_context(patch.object(suite, "run_suite"))
        self.launch = stack.enter_context(patch.object(suite, "launch"))
        self.launch.side_effect = [(0, "enclosing job=0\nresumed\nfresh=true\nreap 1 ms active=0 exit=0\n"), (0, "")]

    def read_report(self):
        report = self.report.read_text(encoding="utf-8")
        self.assertEqual(report.splitlines()[-1], "<!-- Windows host report complete -->")
        return report

    def test_refusal_stops_before_fixtures(self):
        self.launch.side_effect = [(1, "enclosing job=1\nrefused: create suspended 5\n")]
        self.assertEqual(hosted.run(suite, self.report), 1)
        self.launch.assert_called_once_with("normal")
        self.run_suite.assert_not_called()
        report = self.read_report()
        self.assertIn("enclosing job=1", report)
        self.assertIn("refused: create suspended 5", report)
        self.assertIn("| LPAC startup | FAIL |", report)
        self.assertIn("| Suite | UNVERIFIED |", report)

    def test_launcher_error_creates_missing_report_directory(self):
        self.report = self.report.parent / "missing" / "results.md"
        self.launch.side_effect = FileNotFoundError("launcher missing")
        with self.assertRaisesRegex(FileNotFoundError, "launcher missing"):
            hosted.run(suite, self.report)
        self.launch.assert_called_once_with("normal")
        self.run_suite.assert_not_called()
        report = self.read_report()
        self.assertIn("| LPAC startup | FAIL |", report)
        self.assertIn("launcher missing", report)
        self.assertIn("| Suite | UNVERIFIED |", report)

    def test_incomplete_startup_is_not_a_pass(self):
        self.launch.side_effect = [(0, "resumed\n")]
        self.assertEqual(hosted.run(suite, self.report), 1)
        self.run_suite.assert_not_called()

    def test_unverified_does_not_fail_suite(self):
        suite.results.append(("clipboard", "UNVERIFIED", "busy"))
        self.assertEqual(hosted.run(suite, self.report), 0)
        self.run_suite.assert_called_once_with()
        report = self.read_report()
        self.assertIn("| LPAC startup | PASS |", report)
        self.assertIn("| clipboard | UNVERIFIED | busy |", report)
        self.assertIn("| cleanup | PASS | 0 mappings |", report)

    def test_suite_failure_survives_reporting(self):
        suite.row("packages", False, "open | open\n<bad>")
        self.assertEqual(hosted.run(suite, self.report), 1)
        self.assertIn("| packages | FAIL | open &#124; open &lt;bad&gt; |", self.read_report())

    def test_interrupt_keeps_partial_results_and_fails_despite_cleanup(self):
        suite.row("registry default", True, "open -> win5 -> win5")
        self.run_suite.side_effect = KeyboardInterrupt()
        with self.assertRaises(KeyboardInterrupt):
            hosted.run(suite, self.report)
        self.assertIn(("Suite", "FAIL", "KeyboardInterrupt()"), suite.results)
        report = self.read_report()
        self.assertIn("registry default", report)
        self.assertEqual(report.count("| Suite | FAIL |"), 1)
        self.assertIn("| cleanup | PASS |", report)

    def test_exit_during_cleanup_is_reported_and_reraised(self):
        self.launch.side_effect = [(0, "fresh=true\nreap 1 ms active=0 exit=0\n"), SystemExit(2)]
        with self.assertRaises(SystemExit) as raised:
            hosted.run(suite, self.report)
        self.assertEqual(raised.exception.code, 2)
        self.assertIn("| Suite | FAIL | SystemExit(2) |", self.read_report())
