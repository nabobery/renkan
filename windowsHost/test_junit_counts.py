from pathlib import Path
import tempfile
import unittest

import junit_counts

CHAIN = "app.renkan.activation.DesktopHelperChainTest"
CONFINEMENT = "app.renkan.activation.WindowsHelperConfinementTest"


class JunitCountsTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.directory = Path(directory.name)
        self.summary = self.directory / "summary.md"

    def suite(self, name, tests, skipped=0, failures=0, errors=0):
        (self.directory / f"TEST-{name}.xml").write_text(
            f'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="{name}" tests="{tests}" skipped="{skipped}" '
            f'failures="{failures}" errors="{errors}" time="1.0"></testsuite>\n', encoding="utf-8")

    def run_counts(self):
        return junit_counts.main([str(self.directory), CHAIN, CONFINEMENT], {"GITHUB_STEP_SUMMARY": str(self.summary)})

    def test_a_whole_run_passes_and_counts_each_class(self):
        self.suite(CHAIN, 2)
        self.suite(CONFINEMENT, 6)
        self.assertEqual(self.run_counts(), 0)
        text = self.summary.read_text(encoding="utf-8")
        self.assertIn(f"| {CHAIN} | 2 | 0 | 0 |", text)
        self.assertIn(f"| {CONFINEMENT} | 6 | 0 | 0 |", text)
        self.assertIn("Result: PASS", text)

    def test_no_results_fail(self):
        self.assertEqual(self.run_counts(), 1)
        self.assertIn("windowsTest ran no tests", self.summary.read_text(encoding="utf-8"))

    def test_a_required_class_that_ran_nothing_fails(self):
        self.suite(CHAIN, 2)
        self.assertEqual(self.run_counts(), 1)
        self.assertIn(f"{CONFINEMENT} ran no tests", self.summary.read_text(encoding="utf-8"))

    def test_a_skipped_test_fails(self):
        self.suite(CHAIN, 2)
        self.suite(CONFINEMENT, 6, skipped=1)
        self.assertEqual(self.run_counts(), 1)
        self.assertIn(f"{CONFINEMENT} skipped 1", self.summary.read_text(encoding="utf-8"))

    def test_failures_and_errors_fail(self):
        self.suite(CHAIN, 2, errors=1)
        self.suite(CONFINEMENT, 6, failures=2)
        self.assertEqual(self.run_counts(), 1)
        text = self.summary.read_text(encoding="utf-8")
        self.assertIn(f"{CHAIN} failed 1", text)
        self.assertIn(f"{CONFINEMENT} failed 2", text)


if __name__ == "__main__":
    unittest.main()
