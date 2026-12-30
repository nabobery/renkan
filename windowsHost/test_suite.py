from pathlib import Path
import tempfile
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


SURVEY_REPORT = {
    **{f"survey {root}": f"attempted={n} opened={n - 1} denied=1 absent=0 other=0 enumErrors=0 unwalked=0 "
                         f"truncated=none ms=5" for root, n in (("HKLM\\SOFTWARE", 3),
                                                                 ("HKLM\\SYSTEM\\CurrentControlSet", 2),
                                                                 ("HKCU", 7))},
    "survey list": "bytes=90 truncated=0",
    "survey limits": "depth=4 keys=20000 ms=20000 per subtree",
    "target HKCU Environment": "open",
    "target HKCU browsers": "present=1 readable=0 of 7",
}
SURVEY_LISTING = ("#HKLM\\SOFTWARE\n1\tClasses\n#HKLM\\SYSTEM\\CurrentControlSet\n#HKCU\n"
                  "1\tEnvironment\n1\tSoftware\n2\tClasses\n2\tPrivateVendor\n3\tAccount\n")


class SurveyTest(unittest.TestCase):
    def setUp(self):
        suite.results.clear()
        self.addCleanup(suite.results.clear)

    def test_tree_listing_becomes_full_paths(self):
        paths = suite.survey_paths(SURVEY_LISTING)
        self.assertEqual(paths["HKCU"], ["HKCU\\Environment", "HKCU\\Software", "HKCU\\Software\\Classes",
                                         "HKCU\\Software\\PrivateVendor", "HKCU\\Software\\PrivateVendor\\Account"])
        self.assertEqual(paths["HKLM\\SYSTEM\\CurrentControlSet"], [])

    def test_malformed_listing_is_rejected(self):
        for listing in ("1\tOrphan\n", "#HKCU\n2\tSkipped\n", "#HKCU\n1\t\n", "#HKU\n",
                        "#HKLM\\SOFTWARE\n#HKCU\n", SURVEY_LISTING + "#HKCU\n"):
            self.assertIsNone(suite.survey_paths(listing), listing)

    def test_rows_report_aggregates_without_vendor_names(self):
        rows = suite.survey_rows(SURVEY_REPORT, suite.survey_paths(SURVEY_LISTING))
        self.assertEqual({status for _, status, _ in rows}, {"MEASURED"})
        details = dict((name, detail) for name, _, detail in rows)
        self.assertIn("opened 6 of 7 keys, denied 1", details["survey HKCU"])
        self.assertEqual(details["survey HKCU categories"],
                         "Environment, Software, Software\\Classes; 1 other HKCU\\Software keys")
        self.assertIn("HKCU browsers=present=1 readable=0 of 7", details["survey targets"])
        self.assertNotIn("PrivateVendor", repr(rows))
        self.assertNotIn("Account", repr(rows))

    def test_counts_must_match_the_complete_listing(self):
        report = {**SURVEY_REPORT, "survey HKCU": SURVEY_REPORT["survey HKCU"].replace("opened=6", "opened=5")
                  .replace("denied=1", "denied=2")}
        rows = suite.survey_rows(report, suite.survey_paths(SURVEY_LISTING))
        self.assertEqual([status for name, status, _ in rows if name == "survey HKCU"], ["FAIL"])
        truncated = {**report, "survey list": "bytes=90 truncated=1"}
        rows = suite.survey_rows(truncated, suite.survey_paths(SURVEY_LISTING))
        self.assertEqual([status for name, status, _ in rows if name == "survey HKCU"], ["MEASURED"])

    def test_missing_subtree_fails(self):
        report = {key: value for key, value in SURVEY_REPORT.items() if key != "survey HKCU"}
        rows = suite.survey_rows(report, suite.survey_paths(SURVEY_LISTING))
        self.assertIn(("survey HKCU", "FAIL", "missing"), rows)

    def test_survey_keeps_the_key_list_in_a_local_file(self):
        head = "".join(f"{key}={value}\n" for key, value in SURVEY_REPORT.items())
        log = (head + "reap 1 ms active=0 exit=0\n"
               f"survey copy bytes={len(SURVEY_LISTING.encode())}\nsurvey listing:\n" + SURVEY_LISTING)
        with tempfile.TemporaryDirectory() as root, patch.object(suite, "ROOT", Path(root)), \
                patch.object(suite, "launch", return_value=(0, log)), patch.object(suite, "clean", return_value=True):
            suite.registry_survey()
            written, = (Path(root) / "registry-survey").iterdir()
            self.assertIn("HKCU\\Software\\PrivateVendor\\Account\n", written.read_text(encoding="utf-8"))
        self.assertEqual({status for _, status, _ in suite.results}, {"MEASURED"})
        self.assertNotIn("PrivateVendor", repr(suite.results))

    def test_launcher_failure_or_short_copy_fails(self):
        head = "".join(f"{key}={value}\n" for key, value in SURVEY_REPORT.items())
        for code, copied in ((1, len(SURVEY_LISTING.encode())), (0, 3)):
            suite.results.clear()
            log = f"{head}reap 1 ms active=0 exit=0\nsurvey copy bytes={copied}\nsurvey listing:\n{SURVEY_LISTING}"
            with tempfile.TemporaryDirectory() as root, patch.object(suite, "ROOT", Path(root)), \
                    patch.object(suite, "launch", return_value=(code, log)), \
                    patch.object(suite, "clean", return_value=True):
                suite.registry_survey()
                self.assertFalse((Path(root) / "registry-survey").exists())
            self.assertEqual(suite.results[0][:2], ("registry survey", "FAIL"))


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
