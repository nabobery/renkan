from contextlib import ExitStack
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import hosted
import suite

WRITES = "working write=denied\ntemp write=denied\nAC write=wrote\n"
ANSWER = "jvm=answered\nruntime=open\nuser.home=true\njava.io.tmpdir=true\nErrorFileToStderr=true\n"
EXIT = "reap 1 ms active=0 exit=0\n"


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

    def storage_report(self, log, expected, code=0, mode="readonly"):
        self.launch.side_effect = [(0, "fresh=true\n" + EXIT), (code, log), (0, "")]
        self.run_suite.side_effect = lambda: suite.readonly_test(mode)
        self.assertEqual(hosted.run(suite, self.report), expected)
        self.assertEqual(self.launch.call_args_list[1].args, (mode,))
        return self.read_report()

    def test_writable_profile_is_a_measurement(self):
        report = self.storage_report(WRITES + ANSWER + EXIT, 0)
        self.assertIn("| read-only storage | MEASURED | JVM answered, working=denied, temp=denied, AC=wrote |", report)

    def test_denied_writes_and_explicit_startup_failure_are_a_measurement(self):
        report = self.storage_report(WRITES.replace("wrote", "denied") + "jvm=create failed -1\n" + EXIT, 0)
        self.assertIn("| read-only storage | MEASURED | JVM create failed -1, working=denied, temp=denied, AC=denied |",
                      report)

    def test_missing_or_ambiguous_storage_evidence_fails(self):
        for log in (WRITES + EXIT, ANSWER + EXIT, WRITES + "jvm=answered\n" + EXIT, WRITES + ANSWER,
                    WRITES.replace("wrote", "win3") + ANSWER + EXIT, WRITES + "jvm=load failed 0\n" + EXIT):
            with self.subTest(log=log):
                suite.results.clear()
                self.assertIn("| read-only storage | FAIL |", self.storage_report(log, 1))

    def test_storage_cannot_mask_launcher_failure(self):
        self.assertIn("| read-only storage | FAIL |", self.storage_report(WRITES + ANSWER + EXIT, 1, code=1))

    def test_profileless_create_process_file_not_found_is_measured_after_cleanup(self):
        log = "profile=derived\nAC lookup HRESULT=-2147024894\nrefused: create suspended 2\n"
        report = self.storage_report(log, 0, code=1, mode="readonly-profileless")
        self.assertIn("| profileless storage | MEASURED | launch refused: create suspended 2 (no registered profile) |",
                      report)

    def test_profileless_refusal_requires_the_exact_launch_failure(self):
        refusal = "refused: create suspended 2\n"
        for log in (refusal, "profile=derived\nrefused: create suspended 20\n",
                    "profile=derived\nrefused: missing profileless launch paths 0\n",
                    "profile=derived\nresumed\n" + refusal, "profile=derived\n" + refusal + "refused: cleanup 2\n"):
            with self.subTest(log=log):
                suite.results.clear()
                report = self.storage_report(log, 1, code=1, mode="readonly-profileless")
                self.assertIn("| profileless storage | FAIL |", report)

    def test_profileless_refusal_cannot_mask_leftovers(self):
        with patch.object(suite, "clean", side_effect=[False, True]):
            report = self.storage_report("profile=derived\nrefused: create suspended 2\n", 1, code=1,
                                         mode="readonly-profileless")
        self.assertIn("| profileless storage | FAIL |", report)

    def test_profileless_reports_absence_separately_from_access_denied(self):
        for folder, write in (("absent", "win3"), ("absent", "denied"), ("present", "denied"), ("present", "wrote")):
            with self.subTest(folder=folder, write=write):
                suite.results.clear()
                log = "profile=derived\n" + WRITES.replace("wrote", write) + ANSWER + EXIT + f"AC folder={folder}\n"
                report = self.storage_report(log, 0, mode="readonly-profileless")
                self.assertIn(f"| profileless storage | MEASURED | JVM answered, working=denied, temp=denied, "
                              f"AC folder={folder}, AC write={write} |", report)

    def test_profileless_requires_a_derived_sid_and_consistent_folder_evidence(self):
        for log in (WRITES + "AC folder=present\n", "profile=derived\n" + WRITES,
                    "profile=derived\n" + WRITES + "AC folder=absent\n",
                    "profile=derived\n" + WRITES.replace("wrote", "win3") + "AC folder=present\n"):
            with self.subTest(log=log):
                suite.results.clear()
                report = self.storage_report(log + ANSWER + EXIT, 1, mode="readonly-profileless")
                self.assertIn("| profileless storage | FAIL |", report)

    def test_profileless_summary_identifies_a_check_of_the_expected_path(self):
        log = ("profile=derived\nAC lookup HRESULT=-2147024894\n" + WRITES.replace("wrote", "win3")
               + ANSWER + EXIT + "AC folder=absent\n")
        report = self.storage_report(log, 0, mode="readonly-profileless")
        self.assertIn("AC folder=absent, AC write=win3, expected path (lookup HRESULT -2147024894)", report)

    def test_protected_ac_reports_either_write_result_after_dacl_readback(self):
        for outcome in ("denied", "wrote"):
            with self.subTest(outcome=outcome):
                suite.results.clear()
                log = "AC DACL=protected\nresumed\n" + WRITES.replace("wrote", outcome) + ANSWER + EXIT
                report = self.storage_report(log, 0, mode="readonly-ac-denied")
                self.assertIn("| protected AC storage | MEASURED | JVM answered, working=denied, temp=denied, "
                              f"AC={outcome} |", report)

    def test_protected_ac_reports_jvm_creation_failure(self):
        log = "AC DACL=protected\nresumed\n" + WRITES.replace("wrote", "denied") + "jvm=create failed -1\n" + EXIT
        report = self.storage_report(log, 0, mode="readonly-ac-denied")
        self.assertIn("| protected AC storage | MEASURED | JVM create failed -1,", report)

    def test_protected_ac_requires_dacl_evidence_before_resume(self):
        for setup in ("", "resumed\nAC DACL=protected\n", "AC DACL error=set AC DACL 5\nresumed\n"):
            with self.subTest(setup=setup):
                suite.results.clear()
                report = self.storage_report(setup + WRITES + ANSWER + EXIT, 1, mode="readonly-ac-denied")
                self.assertIn("| protected AC storage | FAIL |", report)

    def test_protected_ac_reports_setup_error_as_unverified(self):
        report = self.storage_report("AC DACL error=set AC DACL 5\n", 0, mode="readonly-ac-denied")
        self.assertIn("| protected AC storage | UNVERIFIED | set AC DACL 5 |", report)

    def test_protected_ac_setup_error_cannot_mask_failed_cleanup(self):
        with patch.object(suite, "clean", side_effect=[False, True]):
            report = self.storage_report("AC DACL error=set AC DACL 5\n", 1, mode="readonly-ac-denied")
        self.assertIn("| protected AC storage | FAIL |", report)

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
