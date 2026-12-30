import unittest
from unittest.mock import MagicMock, Mock, patch

import suite


class EvidenceTest(unittest.TestCase):
    def setUp(self):
        suite.results.clear()
        self.addCleanup(suite.results.clear)

    def test_registry_rows_keep_all_three_observations(self):
        control = dict.fromkeys(("registry default", "registry profile", "HKLM version", "HKLM code page"), "open")
        ordinary = {**control, "registry default": "win5"}
        limited = {**ordinary, "HKLM code page": "win5"}
        suite.compare(control, ordinary, limited)
        observations = {name: (status, detail) for name, status, detail in suite.results if name in control}
        self.assertEqual(observations, {
            "registry default": ("PASS", "open -> win5 -> win5"),
            "registry profile": ("PASS", "open -> open -> open"),
            "HKLM version": ("PASS", "open -> open -> open"),
            "HKLM code page": ("FAIL", "open -> open -> win5"),
        })

    def test_job_readback_distinguishes_tokens_before_resume(self):
        for mode, flags in (("check", "noAllAppPkg=0"), ("lpac", "noAllAppPkg=1")):
            log = f"job flags=1 UI=255\n{flags}\nresumed\n"
            suite.job_evidence(mode, log)
            self.assertEqual(suite.results[-1][1:], ("PASS", flags))
            suite.job_evidence("check" if mode == "lpac" else "lpac", log)
            suite.job_evidence(mode, "job flags=1 UI=6\nresumed\n" + flags)
            self.assertEqual([status for _, status, _ in suite.results[-6:]],
                             ["PASS", "PASS", "PASS", "FAIL", "FAIL", "FAIL"])

    def test_groups_cannot_replace_attribute_evidence(self):
        suite.job_evidence("lpac", "job flags=9736 UI=255\ngroups S-1-1-0\nallPackages=0\nresumed\n")
        self.assertEqual(suite.results, [("LPAC UI limits", "PASS", "UI=255"), ("LPAC token", "FAIL", "missing")])

    def test_unavailable_attribute_still_requires_the_shared_file_comparison(self):
        suite.job_evidence("lpac", "job flags=9736 UI=255\ntoken attribute error=87\nnoAllAppPkg=unavailable\nresumed\n")
        self.assertEqual(suite.results[-1], ("LPAC token", "UNVERIFIED", "noAllAppPkg=unavailable"))
        self.assertEqual(suite.table(), 0)
        for ordinary, lpac, expected in (("open", "denied", "PASS"), ("denied", "denied", "FAIL"),
                                         ("open", "open", "FAIL")):
            suite.results.clear()
            suite.compare({"packages": "open"}, {"packages": ordinary}, {"packages": lpac})
            self.assertEqual([status for key, status, _ in suite.results if key == "packages"], [expected])

    def test_attribute_query_failure_is_not_a_rejected_information_class(self):
        for error in ("", "token attribute error=5\n", "token attribute error=122\n"):
            suite.job_evidence("lpac", f"job flags=9736 UI=255\n{error}noAllAppPkg=unavailable\nresumed\n")
            self.assertEqual(suite.results[-1][1], "FAIL")

    def test_scratch_reports_first_poll_and_final_file_separately(self):
        log = ("write limit exceeded at 1200000 bytes\nwrite limit exceeded at 1600000 bytes\n"
               "reap 0.1 ms active=0 exit=77\nscratch file bytes=2097152\n")
        with patch.object(suite, "launch", return_value=(1, log)), patch.object(suite, "clean", return_value=True):
            suite.scratch_test()
        name, status, detail = suite.results[0]
        self.assertEqual((name, status), ("scratch cutoff", "PASS"))
        self.assertIn("1200000", detail)
        self.assertIn("151424 over", detail)
        self.assertIn("2097152", detail)
        self.assertIn("1048576 over", detail)

    def test_job_writes_are_compared_with_the_frame_and_file_without_assuming_pipe_accounting(self):
        log = "marker bytes=36\nresponse bytes=100\n"
        for count in (36, 140):
            suite.exchange_evidence(log + f"WriteTransferCount={count}\n")
            self.assertEqual(suite.results[-1], ("normal writes", "MEASURED",
                             f"WriteTransferCount={count}, response 100 + 4 header, file 36 bytes"))
        suite.exchange_evidence(log)
        self.assertEqual(suite.results[-1][1], "FAIL")

    def test_missing_cutoff_cannot_pass_on_exit_code_alone(self):
        with patch.object(suite, "launch", return_value=(1, "reap 1 ms active=0 exit=77\n")):
            suite.scratch_test()
        self.assertEqual(suite.results[0][1], "FAIL")

    def test_exit_wait_requires_cutoff_after_acknowledgement(self):
        poll = "write limit exceeded at 1200000 bytes\n"
        ack = "reply acknowledged\n"
        for log, expected in ((ack, "FAIL"), (poll + ack, "FAIL"), (ack + poll, "PASS")):
            log += "reap 1 ms active=0 exit=77\nscratch file bytes=1200000\n"
            with patch.object(suite, "launch", return_value=(1, log)), patch.object(suite, "clean", return_value=True):
                suite.scratch_test("after-reply")
            self.assertEqual(suite.results[-1][:2], ("after-reply cutoff", expected))

    def test_dump_in_removed_session_is_visible(self):
        log = ("crash=armed\nHotSpot fatal exception 0xE0524B4E in checks.dll\n"
               "reap 1 ms active=0 exit=1\nsession dump found\n")
        with patch.object(suite, "launch", return_value=(0, log)), patch.object(suite, "clean", return_value=True), \
                patch.object(suite, "dump_roots", return_value=(set(), "global absent")), \
                patch.object(suite, "lifecycle"):
            suite.crash_and_lifecycle()
        self.assertEqual(suite.results[0][1], "PASS")
        self.assertEqual(suite.results[-1][1], "FAIL")
        self.assertIn("1 session", suite.results[-1][2])

    def test_local_dump_key_can_exist_without_custom_folder(self):
        registry = Mock()
        registry.OpenKey.side_effect = [MagicMock(), MagicMock()]
        registry.QueryValueEx.side_effect = FileNotFoundError
        with patch.object(suite, "winreg", registry, create=True), \
                patch.dict(suite.os.environ, LOCALAPPDATA="user", ProgramData="system"):
            _, settings = suite.dump_roots()
        self.assertIn("global present", settings)
        self.assertIn("bootstrap.exe present", settings)


class TableTest(unittest.TestCase):
    def setUp(self):
        suite.results.clear()
        self.addCleanup(suite.results.clear)

    def test_empty_results_fail(self):
        self.assertEqual(suite.table(), 1)

    def test_unverified_and_pass_succeed(self):
        suite.results.append(("clipboard", "UNVERIFIED", "busy"))
        suite.row("cleanup", True)
        self.assertEqual(suite.table(), 0)

    def test_any_failure_fails(self):
        suite.row("packages", False)
        suite.row("cleanup", True)
        self.assertEqual(suite.table(), 1)
