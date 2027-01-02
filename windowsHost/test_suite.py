from contextlib import redirect_stdout
import io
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


SURVEY_TARGETS = {
    "HKCU Internet Settings": "open", "HKCU Environment": "open", "HKCU Volatile Environment": "denied",
    "HKCU Protected Storage": "absent", "HKCU Explorer history": "present=4 readable=4 errors=0 of 4",
    "HKCU browsers": "present=5 readable=1 errors=0 of 7", "HKCU saved sessions": "present=0 readable=0 errors=0 of 6",
    "HKCU identity": "present=4 readable=0 errors=0 of 4", "HKLM Winlogon": "open", "HKLM SAM": "denied",
    "HKLM SECURITY": "denied", "HKLM LSA": "open", "HKLM Environment": "open",
}
SURVEY_REPORT = {
    **{f"survey {root}": f"attempted={n} opened={n - 1} denied=1 absent=0 other=0 enumErrors=0 queryErrors=0 "
                         f"unwalked=0 truncated=none ms=5" for root, n in (("HKLM\\SOFTWARE", 3),
                                                                            ("HKLM\\SYSTEM\\CurrentControlSet", 2),
                                                                            ("HKCU", 7))},
    "survey list": "bytes=123 truncated=0 writeErrors=0",
    "survey limits": "depth=4 keys=20000 ms=20000 per subtree",
    **{f"target {name}": outcome for name, outcome in SURVEY_TARGETS.items()},
}
SURVEY_LISTING = ("#HKLM\\SOFTWARE\n1\tClasses\n#HKLM\\SYSTEM\\CurrentControlSet\n#HKCU\n"
                  "1\tEnvironment\n1\tSoftware\n2\tClasses\n2\tPrivateVendor\n3\tAccount\n")


def survey_rows(report, listing=SURVEY_LISTING):
    return suite.survey_rows(report, suite.survey_paths(listing), len(listing.encode()))


def statuses(rows, name):
    return [status for row_name, status, _ in rows if row_name == name]


def survey_log(report=SURVEY_REPORT, code=0, copied=None, marker="survey listing:\n", listing=SURVEY_LISTING):
    head = "".join(f"{key}={value}\n" for key, value in report.items())
    copied = len(listing.encode()) if copied is None else copied
    return code, f"{head}reap 1 ms active=0 exit=0\nsurvey copy bytes={copied}\n{marker}{listing}"


class SurveyTest(unittest.TestCase):
    def setUp(self):
        suite.results.clear()
        self.addCleanup(suite.results.clear)

    def run_survey(self, launched):
        output = io.StringIO()
        with tempfile.TemporaryDirectory() as root, patch.object(suite, "ROOT", Path(root)), \
                patch.object(suite, "launch", return_value=launched), patch.object(suite, "clean", return_value=True), \
                redirect_stdout(output):
            suite.registry_survey()
            suite.table()
            kept = [path.read_text(encoding="utf-8") for path in (Path(root) / "registry-survey").glob("*")]
        return output.getvalue(), kept

    def test_tree_listing_becomes_full_paths(self):
        paths = suite.survey_paths(SURVEY_LISTING)
        self.assertEqual(paths["HKCU"], ["HKCU\\Environment", "HKCU\\Software", "HKCU\\Software\\Classes",
                                         "HKCU\\Software\\PrivateVendor", "HKCU\\Software\\PrivateVendor\\Account"])
        self.assertEqual(paths["HKLM\\SYSTEM\\CurrentControlSet"], [])

    def test_malformed_listing_is_rejected(self):
        for listing in ("1\tOrphan\n", "#HKCU\n2\tSkipped\n", "#HKCU\n1\t\n", "#HKU\n",
                        "#HKLM\\SOFTWARE\n#HKCU\n", SURVEY_LISTING + "#HKCU\n"):
            self.assertIsNone(suite.survey_paths(listing), listing)

    def test_listing_deeper_than_the_walk_limit_is_rejected(self):
        deep = SURVEY_LISTING + "4\tOne\n5\tTwo\n"
        self.assertIsNotNone(suite.survey_paths(SURVEY_LISTING + "4\tOne\n"))
        self.assertIsNone(suite.survey_paths(deep))

    def test_unicode_line_separators_stay_inside_a_key_name(self):
        listing = SURVEY_LISTING + "3\tA\u2028B\u2029C\u0085D\n"
        self.assertEqual(suite.survey_paths(listing)["HKCU"][-1],
                         "HKCU\\Software\\PrivateVendor\\A\u2028B\u2029C\u0085D")

    def test_full_budget_listing_with_every_header_is_measured(self):
        headers = "#HKLM\\SOFTWARE\n#HKLM\\SYSTEM\\CurrentControlSet\n#HKCU\n"
        entry = "1\t" + "K" * 42 + "\n"
        count = (suite.SURVEY_LIST_BYTES - len(headers)) // len(entry) - 1
        filler = suite.SURVEY_LIST_BYTES - len(headers) - len(entry) * count
        listing = "#HKLM\\SOFTWARE\n" + entry * count + "1\t" + "K" * (filler - 3) + "\n" + headers[15:]
        self.assertEqual(len(listing.encode()), suite.SURVEY_LIST_BYTES)
        report = {**SURVEY_REPORT, "survey list": f"bytes={suite.SURVEY_LIST_BYTES} truncated=1 writeErrors=0",
                  "survey HKLM\\SOFTWARE": f"attempted=20000 opened={count + 2} denied={20000 - count - 2} absent=0 "
                                           f"other=0 enumErrors=0 queryErrors=0 unwalked=0 truncated=keys ms=5",
                  "survey HKCU": SURVEY_REPORT["survey HKCU"].replace("opened=6", "opened=1").replace("denied=1",
                                                                                                    "denied=6")}
        rows = survey_rows(report, listing)
        self.assertEqual({status for _, status, _ in rows}, {"MEASURED"}, rows)

    def test_walk_truncation_reports_categories_as_a_lower_bound(self):
        report = {**SURVEY_REPORT, "survey HKCU": SURVEY_REPORT["survey HKCU"].replace("truncated=none",
                                                                                       "truncated=time")}
        details = dict((name, detail) for name, _, detail in survey_rows(report))
        self.assertTrue(details["survey HKCU categories"].startswith("at least "))

    def test_attempts_must_respect_the_key_limit(self):
        def hkcu(attempted, stop):
            return {**SURVEY_REPORT, "survey HKCU": f"attempted={attempted} opened={attempted - 1} denied=1 absent=0 "
                                                    f"other=0 enumErrors=0 queryErrors=0 unwalked=0 "
                                                    f"truncated={stop} ms=5"}
        self.assertEqual(statuses(survey_rows(hkcu(20001, "keys")), "survey HKCU"), ["FAIL"])
        self.assertEqual(statuses(survey_rows(hkcu(7, "keys")), "survey HKCU"), ["FAIL"])
        self.assertEqual(statuses(survey_rows(hkcu(7, "time")), "survey HKCU"), ["MEASURED"])

    def test_rows_report_aggregates_without_vendor_names(self):
        rows = survey_rows(SURVEY_REPORT)
        self.assertEqual({status for _, status, _ in rows}, {"MEASURED"})
        details = dict((name, detail) for name, _, detail in rows)
        self.assertIn("opened 6 of 7 keys, denied 1", details["survey HKCU"])
        self.assertEqual(details["survey HKCU categories"],
                         "Environment, Software, Software\\Classes; 1 other HKCU\\Software keys")
        self.assertIn("HKCU browsers=present=5 readable=1 of 7", details["survey targets"])
        self.assertIn("bytes=123", details["survey list"])
        self.assertNotIn("PrivateVendor", repr(rows))
        self.assertNotIn("Account", repr(rows))

    def test_counts_must_match_the_complete_listing(self):
        report = {**SURVEY_REPORT, "survey HKCU": SURVEY_REPORT["survey HKCU"].replace("opened=6", "opened=7")
                  .replace("denied=1", "denied=0")}
        self.assertEqual(statuses(survey_rows(report), "survey HKCU"), ["FAIL"])
        truncated = {**report, "survey list": "bytes=123 truncated=1 writeErrors=0"}
        self.assertEqual(statuses(survey_rows(truncated), "survey HKCU"), ["MEASURED"])

    def test_truncated_listing_still_rejects_more_paths_than_opened_keys(self):
        report = {**SURVEY_REPORT, "survey list": "bytes=123 truncated=1 writeErrors=0",
                  "survey HKCU": SURVEY_REPORT["survey HKCU"].replace("opened=6", "opened=3")
                  .replace("denied=1", "denied=4")}
        self.assertEqual(statuses(survey_rows(report), "survey HKCU"), ["FAIL"])

    def test_truncated_listing_reports_categories_as_a_lower_bound(self):
        report = {**SURVEY_REPORT, "survey list": "bytes=123 truncated=1 writeErrors=0"}
        details = {name: detail for name, _, detail in survey_rows(report)}
        self.assertTrue(details["survey HKCU categories"].startswith("at least "), details)

    def test_listed_bytes_must_match_the_copied_listing(self):
        for listed in ("bytes=90 truncated=0 writeErrors=0", "bytes=123 truncated=0", "bytes=123 truncated=3 "
                       "writeErrors=0", "bytes=123 truncated=0 writeErrors=0 extra", "win5", ""):
            report = {**SURVEY_REPORT, "survey list": listed}
            self.assertEqual(statuses(survey_rows(report), "survey list"), ["FAIL"], listed)
        rows = suite.survey_rows(SURVEY_REPORT, suite.survey_paths(SURVEY_LISTING), None)
        self.assertEqual(statuses(rows, "survey list"), ["FAIL"])

    def test_listing_over_the_byte_budget_fails(self):
        report = {**SURVEY_REPORT, "survey list": "bytes=900001 truncated=1 writeErrors=0"}
        rows = suite.survey_rows(report, suite.survey_paths(SURVEY_LISTING), 900001)
        self.assertEqual(statuses(rows, "survey list"), ["FAIL"])

    def test_list_write_errors_fail(self):
        report = {**SURVEY_REPORT, "survey list": "bytes=123 truncated=0 writeErrors=1"}
        self.assertEqual(statuses(survey_rows(report), "survey list"), ["FAIL"])

    def test_enumeration_or_query_errors_fail_the_subtree(self):
        for field in ("enumErrors", "queryErrors"):
            report = {**SURVEY_REPORT, "survey HKCU": SURVEY_REPORT["survey HKCU"].replace(f"{field}=0",
                                                                                        f"{field}=1")}
            self.assertEqual(statuses(survey_rows(report), "survey HKCU"), ["FAIL"], field)

    def test_limits_must_match_the_walk(self):
        for limits in (None, "depth=5 keys=20000 ms=20000 per subtree"):
            report = {**SURVEY_REPORT, "survey limits": limits} if limits else \
                {key: value for key, value in SURVEY_REPORT.items() if key != "survey limits"}
            self.assertEqual(statuses(survey_rows(report), "survey list"), ["FAIL"], limits)

    def test_targets_must_be_the_expected_set_with_valid_outcomes(self):
        missing = {key: value for key, value in SURVEY_REPORT.items() if key != "target HKLM SAM"}
        cases = [missing, {**SURVEY_REPORT, "target HKLM Extra": "open"}]
        for name, outcome in (("HKLM SAM", "win2"), ("HKLM SAM", "readable"),
                              ("HKCU browsers", "present=5 readable=6 errors=0 of 7"),
                              ("HKCU browsers", "present=8 readable=1 errors=0 of 7"),
                              ("HKCU browsers", "present=5 readable=1 errors=0 of 6"),
                              ("HKCU browsers", "present=5 readable=1 errors=1 of 7"),
                              ("HKCU browsers", "present=5 readable=1 of 7"),
                              ("HKCU browsers", "open")):
            cases.append({**SURVEY_REPORT, f"target {name}": outcome})
        for report in cases:
            self.assertEqual(statuses(survey_rows(report), "survey targets"), ["FAIL"], report)

    def test_missing_subtree_fails(self):
        report = {key: value for key, value in SURVEY_REPORT.items() if key != "survey HKCU"}
        self.assertEqual(statuses(survey_rows(report), "survey HKCU"), ["FAIL"])

    def test_survey_keeps_the_key_list_in_a_local_file(self):
        printed, kept = self.run_survey(survey_log())
        self.assertIn("HKCU\\Software\\PrivateVendor\\Account\n", kept[0])
        self.assertEqual({status for _, status, _ in suite.results}, {"MEASURED"})
        self.assertNotIn("PrivateVendor", repr(suite.results))
        self.assertNotIn("PrivateVendor", printed)

    def test_launcher_failure_or_short_copy_fails(self):
        for launched in (survey_log(code=1), survey_log(copied=3)):
            suite.results.clear()
            _, kept = self.run_survey(launched)
            self.assertEqual(kept, [])
            self.assertEqual(suite.results[0][:2], ("registry survey", "FAIL"))

    def test_failed_survey_prints_no_key_names(self):
        for launched in (survey_log(marker=""), survey_log(code=3, marker=""), survey_log(copied=3)):
            suite.results.clear()
            printed, kept = self.run_survey(launched)
            self.assertEqual(kept, [])
            self.assertEqual(suite.results[0][:2], ("registry survey", "FAIL"))
            self.assertNotIn("PrivateVendor", repr(suite.results))
            self.assertNotIn("PrivateVendor", printed)
            self.assertNotIn("Account", printed)

    def test_failed_survey_reports_exit_code_and_copied_bytes(self):
        self.run_survey(survey_log(code=3, copied=7, marker=""))
        self.assertEqual(suite.results[0], ("registry survey", "FAIL",
                                            "launcher exit 3; listing delimiter missing; copied 7 bytes"))


LOWERED_KEYS = ("canary", "child canary", "HKLM SideBySide", "HKLM CurrentVersion", "HKLM Winlogon",
                 "HKLM Environment", "HKCU Environment", "HKCU Desktop", "HKCU Classes")


def lowered_evidence(prefix, thread="primary", capabilities=0, outcome="win5", keys="0 readable=0",
                     tokens="0 capable=0", threads="4 impersonating=0 errors=0"):
    lines = [f"{prefix} thread={thread}", f"{prefix} effective capabilities={capabilities}"]
    lines += [f"{prefix} {name}={outcome}" for name in LOWERED_KEYS]
    lines += [f"{prefix} key handles={keys}", f"{prefix} token handles={tokens}", f"{prefix} threads={threads}"]
    return "\n".join(lines) + "\n"


def lowered_log(mode="lowered", replace=(), code=0):
    log = ("readable canaries=2\njob flags=9736 UI=255\n"
           "token S-1-15-2-1 integrity=S-1-16-4096 capabilities=0 noChild=1\nnoAllAppPkg=1\n"
           "verified pipes=2 suspended handles=2\nimpersonation level=2 capabilities=1\n"
           "impersonation noAllAppPkg=1\nresumed\nlowered strict handles=1\n"
           + lowered_evidence("lowered before", "impersonating level=2 capabilities=1", 1, "open",
                              "2 readable=0", threads="3 impersonating=1 errors=0")
           + lowered_evidence("lowered worker", keys="2 readable=0", threads="4 impersonating=1 errors=0")
           + "lowered held open=open\nlowered held key handles=3 readable=1\n")
    if mode == "lowered":
        log += "lowered jvm=loaded\nlowered winsock=0\n"
    log += ("lowered revert=ok\nlowered other threads=2 ntdll.dll=2\n"
            "lowered registry handles=found=6 cached=1 closed=5 skipped=0 failed=0 remaining=0\n"
            "lowered held after close=closed\n" + lowered_evidence("lowered after"))
    if mode == "lowered":
        log += lowered_evidence("lowered java", threads="17 impersonating=0 errors=0")
        log += lowered_evidence("lowered java thread", threads="18 impersonating=0 errors=0")
    log += "reap 1 ms active=0 exit=0\n"
    for old, new in replace:
        assert old in log, old
        log = log.replace(old, new)
    return code, log


class LoweredTest(unittest.TestCase):
    def setUp(self):
        suite.results.clear()
        self.addCleanup(suite.results.clear)

    def rows(self, mode="lowered", replace=(), code=0):
        with patch.object(suite, "clean", return_value=True):
            return suite.lowered_rows(mode, *lowered_log(mode, replace, code))

    def failed(self, mode="lowered", replace=(), code=0):
        return [name for name, status, _ in self.rows(mode, replace, code) if status == "FAIL"]

    def test_complete_lowering_passes_for_both_modes(self):
        for mode, count in (("lowered", 10), ("lowered-native", 7)):
            rows = self.rows(mode)
            self.assertEqual(self.failed(mode), [], rows)
            self.assertEqual(len([r for r in rows if r[1] == "PASS"]), count, rows)
            self.assertIn(("lowered strict handles", "MEASURED", "1"), rows)
            self.assertIn(("lowered other threads", "MEASURED", "2 ntdll.dll=2"), rows)

    def test_handle_counts_are_reported(self):
        details = {name: detail for name, _, detail in self.rows()}
        self.assertEqual(details["lowered registry handles"],
                         "found 6 (1 cached roots), closed 5, skipped 0, remaining 0")

    def test_a_skipped_handle_is_counted_and_passes_when_none_remain(self):
        rows = self.rows(replace=(("closed=5 skipped=0", "closed=4 skipped=1"),))
        self.assertIn(("lowered registry handles", "PASS", "found 6 (1 cached roots), closed 4, skipped 1, remaining 0"),
                      rows)

    def test_a_missing_thread_report_is_shown(self):
        rows = self.rows(replace=(("lowered other threads=2 ntdll.dll=2\n", ""),))
        self.assertIn(("lowered other threads", "MEASURED", "missing"), rows)

    def test_launcher_failure_fails_the_run(self):
        self.assertIn("lowered run", self.failed(code=1))
        self.assertIn("lowered run", self.failed(replace=(("active=0 exit=0", "active=0 exit=22"),)))

    def test_primary_token_must_lack_capabilities(self):
        self.assertIn("lowered token readback", self.failed(replace=(("capabilities=0 noChild", "capabilities=1 noChild"),)))

    def test_downgraded_impersonation_cannot_pass(self):
        for old, new in (("impersonation level=2", "impersonation level=1"),
                         ("impersonation noAllAppPkg=1", "impersonation noAllAppPkg=0")):
            self.assertIn("lowered token readback", self.failed(replace=((old, new),)))
        before = "lowered before thread=impersonating level=2 capabilities=1"
        self.assertIn("lowered before", self.failed(replace=((before, "lowered before thread=primary"),)))

    def test_canaries_must_be_readable_before_lowering(self):
        for name in ("canary", "child canary"):
            failed = self.failed(replace=((f"lowered before {name}=open", f"lowered before {name}=win2"),))
            self.assertIn("lowered before", failed, name)

    def test_handle_scan_must_detect_the_held_canary(self):
        failed = self.failed(replace=(("held key handles=3 readable=1", "held key handles=3 readable=0"),))
        self.assertIn("lowered before", failed)

    def test_startup_thread_must_run_on_the_primary_token(self):
        failed = self.failed(replace=(("lowered worker canary=win5", "lowered worker canary=open"),))
        self.assertIn("lowered startup thread", failed)

    def test_any_reachable_key_after_lowering_fails(self):
        for prefix in ("after", "java", "java thread"):
            for name in LOWERED_KEYS:
                failed = self.failed(replace=((f"lowered {prefix} {name}=win5\n", f"lowered {prefix} {name}=open\n"),))
                self.assertIn(f"lowered {prefix}", failed, (prefix, name))

    def test_absent_canary_is_not_a_denial(self):
        failed = self.failed(replace=(("lowered after canary=win5", "lowered after canary=win2"),))
        self.assertIn("lowered after", failed)

    def test_kept_registry_handles_fail(self):
        for old, new, expected in (
                ("remaining=0", "remaining=1", ["lowered registry handles"]),
                ("failed=0", "failed=1", ["lowered registry handles"]),
                ("held after close=closed", "held after close=open", ["lowered registry handles"]),
                ("found=6 cached=1", "found=7 cached=1", ["lowered registry handles"]),
                ("closed=5 skipped=0", "closed=5 skipped=1", ["lowered registry handles"]),
                ("skipped=0 ", "", ["lowered registry handles"]),
                ("lowered after key handles=0 readable=0", "lowered after key handles=1 readable=0", ["lowered after"]),
                ("lowered java key handles=0 readable=0", "lowered java key handles=1 readable=1", ["lowered java"])):
            self.assertEqual(self.failed(replace=((old, new),)), expected, old)

    def test_every_key_must_open_before_lowering(self):
        for name in LOWERED_KEYS:
            failed = self.failed(replace=((f"lowered before {name}=open\n", f"lowered before {name}=win5\n"),))
            self.assertEqual(failed, ["lowered before"], name)

    def test_a_scan_that_saw_no_threads_fails(self):
        for prefix in ("after", "java", "java thread"):
            old = f"lowered {prefix} threads="
            code, log = lowered_log()
            line = next(line for line in log.splitlines() if line.startswith(old))
            failed = self.failed(replace=((line, old + "0 impersonating=0 errors=0"),))
            self.assertEqual(failed, ["lowered " + prefix], prefix)

    def test_token_readback_comes_only_from_the_launcher_before_resume(self):
        readback = "impersonation level=2 capabilities=1\nimpersonation noAllAppPkg=1\n"
        primary = "token S-1-15-2-1 integrity=S-1-16-4096 capabilities=0 noChild=1\n"
        for moved in (readback, primary):
            code, log = lowered_log()
            log = log.replace(moved, "").replace("resumed\n", "resumed\n" + moved)
            with patch.object(suite, "clean", return_value=True):
                rows = suite.lowered_rows("lowered", code, log)
            self.assertEqual([name for name, status, _ in rows if status == "FAIL"], ["lowered token readback"], moved)

    def test_token_readback_needs_the_resume_marker(self):
        for mode in ("lowered", "lowered-native"):
            code, log = lowered_log(mode)
            self.assertIn("resumed\n", log, mode)
            with patch.object(suite, "clean", return_value=True):
                rows = suite.lowered_rows(mode, code, log.replace("resumed\n", ""))
            self.assertIn("lowered token readback", [name for name, status, _ in rows if status == "FAIL"], mode)

    def test_empty_thread_evidence_fails_without_raising(self):
        for mode, prefixes in (("lowered", ("after", "java", "java thread")), ("lowered-native", ("after",))):
            for prefix in prefixes:
                old = f"lowered {prefix} threads="
                code, log = lowered_log(mode)
                line = next(line for line in log.splitlines() if line.startswith(old))
                for empty in ("", "   "):
                    failed = self.failed(mode, replace=((line, old + empty),))
                    self.assertIn("lowered " + prefix, failed, (mode, prefix, empty))

    def test_capable_tokens_or_impersonating_threads_fail(self):
        for old, new in (("lowered after token handles=0 capable=0", "lowered after token handles=1 capable=1"),
                         ("lowered after threads=4 impersonating=0", "lowered after threads=4 impersonating=1"),
                         ("lowered after threads=4 impersonating=0 errors=0", "lowered after threads=4 impersonating=0 errors=1"),
                         ("lowered after effective capabilities=0", "lowered after effective capabilities=1"),
                         ("lowered after thread=primary", "lowered after thread=win5")):
            self.assertIn("lowered after", self.failed(replace=((old, new),)), old)

    def test_jvm_mode_requires_load_winsock_revert_and_java_evidence(self):
        for old, new in (("lowered jvm=loaded", "lowered jvm=load failed 5"), ("lowered winsock=0", "lowered winsock=10091")):
            self.assertIn("lowered JVM load", self.failed(replace=((old, new),)))
        self.assertIn("lowered revert", self.failed(replace=(("revert=ok", "revert=win5"),)))
        code, log = lowered_log()
        log = "".join(line + "\n" for line in log.splitlines() if not line.startswith("lowered java thread "))
        with patch.object(suite, "clean", return_value=True):
            rows = suite.lowered_rows("lowered", code, log)
        self.assertIn(("lowered java thread", "FAIL"), [row[:2] for row in rows])

    def test_lowered_denials_compare_with_the_control(self):
        before = {**dict.fromkeys(suite.DENIALS, "open"), "registry profile": "open", "HKLM version": "open",
                  "HKLM code page": "open", "environment": "open", **{k: v for k, v in suite.EXPECTED.items()
                                                                     if k not in ("environment", "registry profile",
                                                                                  "HKLM version", "HKLM code page")}}
        lowered = {**{key: errors[0] for key, errors in suite.DENIALS.items()},
                   "loopback": "SocketException:Unrecognized Windows Sockets error: 5: socket",
                   "network": "SocketException:Unrecognized Windows Sockets error: 5: socket",
                   "child": "CreateProcess error=367, blocked", **suite.EXPECTED,
                   "registry profile": "win5", "HKLM version": "win5", "HKLM code page": "win5"}
        with patch.dict(suite.os.environ, RENKAN_CLIPBOARD_FIXTURE="1"):
            suite.compare_lowered(before, lowered)
        self.assertEqual({status for _, status, _ in suite.results}, {"PASS"}, suite.results)
        self.assertTrue(all(name.startswith("lowered ") for name, _, _ in suite.results))
        for key, value in (("HKLM version", "open"), ("registry profile", "open"), ("secret", "open"),
                           ("network", "SocketException:Unrecognized Windows Sockets error: 6: socket")):
            suite.results.clear()
            with patch.dict(suite.os.environ, RENKAN_CLIPBOARD_FIXTURE="1"):
                suite.compare_lowered(before, {**lowered, key: value})
            self.assertEqual(statuses(suite.results, "lowered " + key), ["FAIL"], key)

    def test_unlowered_lpac_still_rejects_the_lowered_socket_error(self):
        for key in ("loopback", "network"):
            suite.results.clear()
            suite.compare({key: "open"}, {key: suite.SOCKET_DENIED[0]}, {key: suite.LOWERED_SOCKET[0]})
            self.assertEqual(statuses(suite.results, key), ["FAIL"], key)
            suite.results.clear()
            suite.compare({key: "open"}, {key: suite.LOWERED_SOCKET[0]}, {key: suite.SOCKET_DENIED[0]})
            self.assertEqual(statuses(suite.results, key), ["FAIL"], key)

    def test_job_evidence_labels_lowered_modes(self):
        for mode, label in (("lowered", "Lowered"), ("lowered-native", "Lowered native")):
            suite.results.clear()
            suite.job_evidence(mode, lowered_log(mode)[1])
            self.assertEqual(suite.results, [(label + " UI limits", "PASS", "UI=255"),
                                             (label + " token", "PASS", "noAllAppPkg=1")])


class ProfilesTest(unittest.TestCase):
    def test_missing_mappings_key_holds_no_profiles(self):
        registry = Mock()
        registry.OpenKey.side_effect = FileNotFoundError
        with patch.object(suite, "winreg", registry, create=True):
            self.assertEqual(suite.profiles(), set())

    def test_other_mappings_errors_propagate(self):
        registry = Mock()
        registry.OpenKey.side_effect = PermissionError
        with patch.object(suite, "winreg", registry, create=True):
            with self.assertRaises(PermissionError):
                suite.profiles()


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
