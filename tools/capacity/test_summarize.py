#!/usr/bin/env python3
"""Checks the summariser's ledgers, its gates and its separation of the platforms."""

import io
import json
import os
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import summarize

MIB = 1024 * 1024

RESTORE_TIMINGS = {
    "importWrite": 900,
    "competingSave": 120,
    "readingPlaceSave": 110,
    "postCommitPublication": 200,
    "firstListing": 1000,
    "bookmarkRelist": 400,
    "rescan": 800,
    "reopen": 1200,
    "integrityCheck": 60,
    "foreignKeyCheck": 20,
}

MERGE_SCENARIOS = ("merge", "mergemeasured")

MERGE_TIMINGS = {
    "importWrite": 900,
    "readingPlaceSave": 700,
    "firstListing": 1000,
    "mixedRescan": 900,
    "localOnlyRescan": 300,
    "controlSetup": 200,
    "localChapters": 500,
    "reopen": 1200,
    "integrityCheck": 60,
    "foreignKeyCheck": 20,
}

COLD_TIMINGS = {"reopen": 1200, "integrityCheck": 60, "foreignKeyCheck": 20}


def timings_for(scenario, first_listing, drop=()):
    """What the scenario records, with [first_listing] and without the figures in [drop]."""
    if scenario.lower() in MERGE_SCENARIOS:
        timings = dict(MERGE_TIMINGS)
    elif scenario == "cold":
        timings = dict(COLD_TIMINGS)
    else:
        timings = dict(RESTORE_TIMINGS)
    if first_listing is not None and "firstListing" in timings:
        timings["firstListing"] = first_listing
    for name in drop:
        timings.pop(name, None)
    return timings


def result(
    platform,
    scenario,
    run,
    first_listing,
    java_peak,
    ballast,
    native=None,
    heap=512,
    chapters=1000,
    outcome=None,
    passed=True,
    checks=None,
    drop=(),
):
    peak = {"javaPeak": java_peak, "ballastBytes": ballast, "pssOrRssPeak": java_peak + MIB}
    if native is not None:
        peak["nativePeak"] = native
    return {
        "platform": platform,
        "heapClassMiB": heap,
        "maxMemory": 512 * MIB,
        "productionAvailableBytes": 298 * MIB,
        "availableBytes": 298 * MIB,
        "previewShareBytes": 234 * MIB,
        "mergeShareBytes": 64 * MIB,
        "mergeReservedPeakBytes": 24 * MIB if scenario.lower() in MERGE_SCENARIOS else 0,
        "admitted": (outcome or "imported") in ("imported", "merged"),
        "ballastBytes": ballast,
        "memoryClassMiB": 256,
        "largeMemoryClassMiB": 512,
        "scenario": scenario,
        "shape": "uniform",
        "chapters": chapters,
        "seed": 1,
        "run": run,
        "outcome": outcome or ("merged" if scenario.lower() in MERGE_SCENARIOS else "imported"),
        "passed": passed,
        "reason": None if passed else "it failed",
        "timings": timings_for(scenario, first_listing, drop),
        "memory": {"all": peak},
        "disk": {"db": MIB, "journal": 0, "wal": 0, "staging": 0, "dbPlusJournal": MIB},
        "initialDbBytes": 0,
        "freeBytesDb": 4096 * MIB,
        "freeBytesStaging": 4096 * MIB,
        "diskGate": {"freeBytes": 4096 * MIB, "neededBytes": MIB, "passed": True},
        "restoreUsage": [],
        "mergeUsage": [],
        "expected": {},
        "found": {},
        "checks": checks if checks is not None else {"importWrite": True, "integrity": True},
    }


COLD_REFUSAL_REASON = "its setup restore was refused by the preview limits, as expected"


def runner_line(scenario, run, outcome, passed, reason, platform="desktop", heap=512, chapters=1000):
    """A line a runner writes itself, in the shape the emulator script and the desktop runner both write."""
    return {
        "platform": platform,
        "heapClassMiB": heap,
        "maxMemory": 0,
        "productionAvailableBytes": 0,
        "availableBytes": 0,
        "previewShareBytes": 0,
        "mergeShareBytes": 0,
        "mergeReservedPeakBytes": 0,
        "admitted": False,
        "ballastBytes": 0,
        "memoryClassMiB": None,
        "largeMemoryClassMiB": None,
        "scenario": scenario,
        "shape": "uniform",
        "chapters": chapters,
        "seed": 0,
        "run": run,
        "outcome": outcome,
        "passed": passed,
        "reason": reason,
        "timings": {},
        "memory": {},
        "disk": {},
        "freeBytesDb": 0,
        "freeBytesStaging": 0,
        "diskGate": {"freeBytes": 0, "neededBytes": 0, "passed": False},
        "restoreUsage": [],
        "mergeUsage": [],
        "expected": {},
        "found": {},
        "checks": {},
    }


FIXTURE = [
    result("desktop", "restore", run, 3000 if run == 5 else 1000, 400 * MIB, 100 * MIB)
    for run in range(1, 6)
] + [result("android", "merge", 1, 1500, 200 * MIB, 0, native=48 * MIB, heap=256)]


def gates_of(lines):
    """The gates of the one group that [lines] hold."""
    rows = summarize.rows_for(lines)
    assert len(rows) == 1, rows
    return rows[0]["gates"]


def normal_heap_run(run=1):
    line = result("android", "merge", run, 500, 23 * MIB, 0, native=10 * MIB, heap=128)
    budget = 128 * MIB * 112 // 192
    line.update(
        normalHeap={"model": "Test model", "api": 29, "batch": "lab-a"},
        maxMemory=128 * MIB, memoryClassMiB=128,
        availableBytes=budget, productionAvailableBytes=budget,
        previewShareBytes=budget - budget // 4, mergeShareBytes=budget // 4, mergeReservedPeakBytes=14 * MIB,
    )
    return line


class SummarizeTest(unittest.TestCase):

    def test_sqlite_diagnostics_stay_per_run_and_out_of_gates(self):
        run = normal_heap_run()
        run["sqliteProfile"] = {
            "writeCacheBytes": 123456, "writeSamples": 16, "listingCacheBytes": 654321, "listingSamples": 3,
            "beginNanos": 1000000, "commitNanos": 2000000, "otherNanos": 3000000,
            "statements": {"chapter": {"prepares": 1000, "steps": 2000,
                                       "prepareNanos": 12500000, "stepNanos": 20700000}},
        }
        second = normal_heap_run(2)
        second["sqliteProfile"] = dict(run["sqliteProfile"], writeCacheBytes=222222, listingCacheBytes=333333)
        report = "\n".join(self.lines([run, second]))
        sections = report.split("#### ")[1:]
        self.assertEqual(2, len(sections))
        self.assertIn(", run 1,", sections[0])
        self.assertIn("write 123456 (16 samples), listing 654321 (3 samples)", sections[0])
        self.assertIn(", run 2,", sections[1])
        self.assertIn("write 222222 (16 samples), listing 333333 (3 samples)", sections[1])
        self.assertIn("| chapter | 1000 | 2000 | 12.5 | 20.7 |", report)
        self.assertNotIn("passingRuns", report)
        with self.assertRaisesRegex(SystemExit, "separately"):
            self.lines([run, normal_heap_run(2)])

    def test_sqlite_missing_samples_cannot_pass_as_zero(self):
        run = normal_heap_run()
        run["sqliteProfile"] = {}
        with self.assertRaisesRegex(SystemExit, "SQLite"):
            self.lines([run])
        run.update(passed=False, outcome="failed")
        self.assertIn("failed", "\n".join(self.lines([run])))

    def test_only_empty_failure_lines_can_lack_the_profile_marker(self):
        profile = dict(normal_heap_run(), passed=False, outcome="failed", sqliteProfile={})
        killed = runner_line("merge", 2, "processEnded", False, "killed", platform="android", heap=128)
        self.assertIn("processEnded", "\n".join(self.lines([profile, killed])))
        failed = dict(normal_heap_run(2), passed=False, outcome="outOfMemory", timings={})
        with self.assertRaisesRegex(SystemExit, "separately"):
            self.lines([profile, failed])

    def test_invalid_sqlite_profile_has_a_run_number(self):
        for invalid in (None, {"writeCacheBytes": 1, "writeSamples": 1, "listingCacheBytes": 2,
                               "listingSamples": 2, "statements": {"chapter": {}}}):
            with self.assertRaisesRegex(SystemExit, "SQLite profile for run 3"):
                self.lines([dict(normal_heap_run(3), sqliteProfile=invalid)])

    def test_normal_heap_ledger_names_the_batch_and_shares_without_claiming_a_reserve(self):
        lines = [normal_heap_run(i) for i in range(1, 6)]
        lines[0]["mergeReservedPeakBytes"] = 12 * MIB
        report = summarize.ledger(summarize.rows_for(lines))
        self.assertIn("## android (normal heap, Test model, API 29, lab-a)", report)
        cells = self.cells(report, self.header(report, "native MiB"), "| 128 | 1000 | merge |")
        self.assertEqual("56.0", cells["preview share MiB"])
        self.assertEqual("18.7", cells["merge share MiB"])
        self.assertEqual("14.0", cells["merge reserved peak MiB"])
        self.assertEqual("undefined", gates_of(lines)["nativeHeadroom"])

    def test_normal_heap_cli_accepts_a_restore_without_a_merge_share(self):
        line = normal_heap_run()
        line.update(scenario="restore", outcome="imported", timings=RESTORE_TIMINGS,
                    previewShareBytes=line["availableBytes"], mergeShareBytes=0, mergeReservedPeakBytes=0)
        report = self.lines([line])
        cells = self.cells(report, self.header(report, "native MiB"), "| 128 | 1000 | restore |")
        self.assertEqual("74.7", cells["preview share MiB"])
        self.assertEqual("0.0", cells["merge share MiB"])
        self.assertEqual("0.0", cells["merge reserved peak MiB"])

    def test_normal_heap_data_cannot_pool_with_legacy_or_another_batch_or_device(self):
        line = normal_heap_run()
        legacy = normal_heap_run(2)
        del legacy["normalHeap"]
        for other in [legacy] + [
            dict(normal_heap_run(2), normalHeap=dict(line["normalHeap"], **change))
            for change in (dict(batch="lab-b"), dict(model="Other"), dict(api=30))
        ]:
            with self.subTest(other=other.get("normalHeap")), self.assertRaises(SystemExit):
                summarize.rows_for([line, other])

    def test_normal_heap_measurements_need_a_real_class_zero_ballast_and_complete_peaks(self):
        for change in (
            dict(memoryClassMiB=192), dict(maxMemory=256 * MIB), dict(ballastBytes=MIB),
            dict(normalHeap={}), dict(mergeShareBytes=None), dict(previewShareBytes=None),
            dict(mergeReservedPeakBytes=None),
        ):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                summarize.rows_for([normal_heap_run(), dict(normal_heap_run(2), **change)])
        for name, value in (("nativePeak", None), ("pssOrRssPeak", 0), ("javaPeak", 0), ("ballastBytes", MIB)):
            line = normal_heap_run(2)
            line["memory"]["all"][name] = value
            with self.subTest(name=name), self.assertRaises(SystemExit):
                summarize.rows_for([normal_heap_run(), line])

    def test_normal_heap_failure_without_samples_still_counts(self):
        failed = dict(normal_heap_run(6), passed=False, outcome="outOfMemory", memory={})
        lines = [normal_heap_run(i) for i in range(1, 6)] + [failed]
        self.assertFalse(gates_of(lines)["passingRuns"])
        self.assertFalse(gates_of(lines)["noFailures"])

    def test_a_foreground_run_that_left_the_top_fails_the_gates(self):
        def foreground(run, **held):
            line = normal_heap_run(run)
            line["normalHeap"] = dict(line["normalHeap"], foreground=True)
            line["scheduling"] = {"started": {}, "ended": {}, **held}
            return line

        kept = [foreground(run, stayedOnTop=True) for run in range(1, 6)]
        self.assertTrue(gates_of(kept)["passingRuns"])
        self.assertTrue(gates_of(kept)["noFailures"])
        for held in (dict(stayedOnTop=False), {}):
            with self.subTest(held=held):
                lines = kept + [foreground(6, **held)]
                self.assertFalse(gates_of(lines)["passingRuns"], "a run that left the top counted as passing")
                self.assertFalse(gates_of(lines)["noFailures"], "a run that left the top left the group clean")

    def test_a_foreground_run_that_left_the_top_adds_nothing_to_the_passing_share_maxima(self):
        lines = []
        for run in range(1, 6):
            line = normal_heap_run(run)
            line["normalHeap"] = dict(line["normalHeap"], foreground=True)
            line["scheduling"] = {"started": {}, "ended": {}}
            lines.append(line)
        report = summarize.ledger(summarize.rows_for(lines))
        cells = self.cells(report, self.header(report, "native MiB"), "| 128 | 1000 | merge |")
        for column in ("preview share MiB", "merge share MiB", "merge reserved peak MiB"):
            self.assertEqual("-", cells[column], column)

    def test_normal_heap_counts_a_killed_attempt_in_either_order(self):
        killed = runner_line("merge", 6, "processEnded", False, "killed", platform="android", heap=128)
        passed = [normal_heap_run(i) for i in range(1, 6)]
        for position in (0, len(passed)):
            with self.subTest(position=position):
                lines = passed.copy()
                lines.insert(position, killed)
                report = self.lines(lines)
                self.assertIn("## android (normal heap, Test model, API 29, lab-a)", report)
                prefix = "| 128 | 1000 | merge |"
                counts = self.cells(report, self.header(report, "runs"), prefix)
                self.assertEqual("merged x5, processEnded x1", counts["outcomes"])
                metrics = self.cells(report, self.header(report, "native MiB"), prefix)
                self.assertEqual("18.7", metrics["merge share MiB"])
                gates = self.cells(report, self.header(report, "passingRuns"), prefix)
                self.assertEqual("fail", gates["passingRuns"])
                self.assertEqual("fail", gates["noFailures"])

    def test_normal_heap_rejects_foreign_or_invalid_failure_records(self):
        killed = runner_line("merge", 2, "processEnded", False, "killed", platform="android", heap=128)
        for change in (
            dict(platform="desktop"), dict(passed=None), dict(normalHeap=None),
            dict(normalHeap=normal_heap_run()["normalHeap"]),
            dict(memory=normal_heap_run()["memory"]), dict(timings=MERGE_TIMINGS),
        ):
            with self.subTest(change=change), self.assertRaises(SystemExit):
                summarize.rows_for([dict(killed, **change), normal_heap_run()])

    def test_historical_publication_key_keeps_its_values_and_gate(self):
        line = result("desktop", "restore", 1, 1000, 100 * MIB, 0)
        line["timings"]["competingListing"] = line["timings"].pop("postCommitPublication")
        row = summarize.rows_for([line])[0]
        self.assertEqual((200, 200), row["timings"]["postCommitPublication"])
        self.assertTrue(row["gates"]["postCommitPublication"])

    def test_one_smaller_actual_heap_disqualifies_the_group(self):
        lines = [dict(FIXTURE[0], maxMemory=256 * MIB), FIXTURE[1]]
        self.assertIsNone(gates_of(lines)["javaHeadroom"])

    def lines(self, results=FIXTURE):
        with tempfile.NamedTemporaryFile("w", suffix=".jsonl", delete=False, encoding="utf-8") as stream:
            for line in results:
                stream.write(json.dumps(line) + "\n")
            path = stream.name
        try:
            out = io.StringIO()
            with redirect_stdout(out):
                summarize.main([path])
            return out.getvalue().splitlines()
        finally:
            os.unlink(path)

    def sections(self):
        """The lines of each platform's own section, which never holds another platform's runs."""
        sections = {}
        current = None
        for line in self.lines():
            if line.startswith("## "):
                current = line[3:].strip()
                sections[current] = []
            elif current is not None:
                sections[current].append(line)
        return sections

    def header(self, section, column):
        return next(index for index, line in enumerate(section) if f"| {column} |" in line)

    def cells(self, section, header, prefix):
        names = [name.strip() for name in section[header].strip("|").split("|")]
        row = next(line for line in section[header:] if line.startswith(prefix))
        return dict(zip(names, [cell.strip() for cell in row.strip("|").split("|")]))

    def test_each_platform_gets_its_own_section(self):
        sections = self.sections()
        self.assertEqual(["android", "desktop"], sorted(sections))
        self.assertEqual(3, len([line for line in sections["desktop"] if line.startswith("| 512 | 1000 |")]))
        self.assertEqual(3, len([line for line in sections["android"] if line.startswith("| 256 | 1000 |")]))
        self.assertEqual([], [line for line in sections["android"] if line.startswith("| 512 |")])

    def test_a_group_counts_its_runs_and_what_they_ended_as(self):
        desktop = self.sections()["desktop"]
        runs = self.cells(desktop, self.header(desktop, "runs"), "| 512 | 1000 | restore |")
        self.assertEqual("5", runs["runs"])
        self.assertEqual("5", runs["passed"])
        self.assertEqual("imported x5", runs["outcomes"])

    def test_a_timing_shows_its_median_and_its_worst(self):
        desktop = self.sections()["desktop"]
        metrics = self.cells(desktop, self.header(desktop, "importWrite ms"), "| 512 | 1000 | restore |")
        self.assertEqual("1000 / 3000", metrics["firstListing ms"])
        self.assertEqual("900", metrics["importWrite ms"])

    def test_a_gate_holds_only_when_every_run_holds_it(self):
        desktop = self.sections()["desktop"]
        gates = self.cells(desktop, self.header(desktop, "transaction"), "| 512 | 1000 | restore |")
        self.assertEqual("pass", gates["transaction"])
        self.assertEqual("fail", gates["firstListing"], "one run over the limit fails the gate")
        self.assertEqual("pass", gates["javaHeadroom"])
        self.assertEqual("pass", gates["freeSpace"])
        self.assertEqual("pass", gates["passingRuns"])
        self.assertEqual("pass", gates["noFailures"])

    def test_the_java_headroom_is_measured_above_the_ballast(self):
        desktop = self.sections()["desktop"]
        metrics = self.cells(desktop, self.header(desktop, "importWrite ms"), "| 512 | 1000 | restore |")
        # 400 MiB of peak less 100 MiB of ballast.
        self.assertEqual("300.0", metrics["Java - ballast MiB"])

    def test_a_device_figure_carries_the_native_heap(self):
        android = self.sections()["android"]
        metrics = self.cells(android, self.header(android, "importWrite ms"), "| 256 | 1000 | merge |")
        self.assertEqual("48.0", metrics["native MiB"])
        self.assertEqual("merged x1", self.cells(android, self.header(android, "runs"), "| 256 | 1000 | merge |")["outcomes"])

    def test_a_class_above_the_heap_is_not_gated(self):
        lines = [dict(FIXTURE[-1], heapClassMiB=1024)]
        rows = summarize.rows_for(lines)
        self.assertIsNone(rows[0]["gates"]["javaHeadroom"])

    def test_a_result_it_cannot_read_names_the_line(self):
        with tempfile.NamedTemporaryFile("w", suffix=".jsonl", delete=False, encoding="utf-8") as stream:
            stream.write("{}\n\nnot a result\n")
            path = stream.name
        try:
            with self.assertRaises(SystemExit) as failed:
                summarize.main([path])
            self.assertIn(path, str(failed.exception))
        finally:
            os.unlink(path)

    def test_a_killed_run_fails_the_gates(self):
        killed = result(
            "desktop", "restore", 6, 1000, 400 * MIB, 100 * MIB,
            outcome="processEnded", passed=False, checks={"importWrite": False},
        )
        gates = gates_of(FIXTURE[:5] + [killed])
        self.assertFalse(gates["noFailures"], "a killed run leaves the group clean")
        self.assertFalse(gates["passingRuns"], "a group with a killed run passed")

    def test_a_group_without_a_failure_holds_the_no_failure_gate(self):
        self.assertTrue(gates_of(FIXTURE[:5])["noFailures"])

    def test_a_missing_figure_fails_the_gate_it_feeds(self):
        without = [result("desktop", "restore", run, 1000, 400 * MIB, 100 * MIB, drop=("firstListing",)) for run in range(1, 6)]
        gates = gates_of(without)
        self.assertFalse(gates["firstListing"], "a gate held although no run measured its figure")
        self.assertTrue(gates["transaction"], "the figures that were measured keep their gates")

    def test_a_figure_a_scenario_does_not_measure_is_not_gated(self):
        cold = [result("desktop", "cold", run, None, 300 * MIB, 100 * MIB) for run in range(1, 6)]
        gates = gates_of(cold)
        self.assertIsNone(gates["transaction"], "a cold open was gated on a transaction it never has")
        self.assertIsNone(gates["firstListing"])
        self.assertTrue(gates["coldStart"])

    def test_a_repeated_run_index_counts_once(self):
        runs = [result("desktop", "restore", run, 1000, 400 * MIB, 100 * MIB) for run in (1, 2, 3, 4, 4)]
        self.assertFalse(gates_of(runs)["passingRuns"], "a repeated run counted as two")
        five = [result("desktop", "restore", run, 1000, 400 * MIB, 100 * MIB) for run in (1, 2, 3, 4, 5)]
        self.assertTrue(gates_of(five)["passingRuns"])

    def test_the_native_headroom_is_undefined_until_a_budget_is_set(self):
        desktop = self.sections()["desktop"]
        gates = self.cells(desktop, self.header(desktop, "transaction"), "| 512 | 1000 | restore |")
        self.assertEqual("undefined", gates["nativeHeadroom"], "native headroom claims a verdict without a budget")
        android = self.sections()["android"]
        self.assertEqual("undefined", self.cells(android, self.header(android, "transaction"), "| 256 | 1000 | merge |")["nativeHeadroom"])

    def test_a_merge_that_missed_a_figure_fails_its_gate(self):
        # The scenario is named as CapacityResult.toJsonLine writes it, which is lowercase.
        without = [
            result("desktop", "merge", run, 1000, 400 * MIB, 100 * MIB, drop=("firstListing",))
            for run in range(1, 6)
        ]
        gates = gates_of(without)
        self.assertFalse(gates["firstListing"], "a merge held its first listing gate without measuring one")
        self.assertTrue(gates["transaction"], "the figures that were measured keep their gates")

    def test_historical_merges_keep_their_own_gates(self):
        current = result("desktop", "merge", 1, 1000, 400 * MIB, 0)
        historical = result("desktop", "mergemeasured", 1, 3000, 400 * MIB, 0)
        rows = summarize.rows_for([historical, current])
        self.assertEqual(["merge", "mergemeasured"], [row["scenario"] for row in rows])
        self.assertTrue(rows[0]["gates"]["firstListing"])
        self.assertFalse(rows[1]["gates"]["firstListing"])
        self.assertIsNone(rows[1]["gates"]["competingSave"])
        self.assertEqual((900, 900), rows[1]["timings"]["mixedRescan"])

    def test_a_reading_place_save_has_its_own_gate_beside_the_category_save_proxy(self):
        slow = [result("desktop", "merge", run, 1000, 400 * MIB, 0) for run in range(1, 6)]
        for run in slow:
            run["timings"]["readingPlaceSave"] = 2500
        gates = summarize.rows_for(slow)[0]["gates"]
        self.assertFalse(gates["readingPlaceSave"])
        self.assertIsNone(gates["competingSave"], "a merge times no category save")
        unmeasured = [result("desktop", "restore", run, 1000, 400 * MIB, 0, drop=("readingPlaceSave",)) for run in range(1, 6)]
        gates = summarize.rows_for(unmeasured)[0]["gates"]
        self.assertFalse(gates["readingPlaceSave"], "a restore that didn't time the save has a gap")
        self.assertTrue(gates["competingSave"])
        historical = [
            result("desktop", "mergemeasured", run, 1000, 400 * MIB, 0, drop=("readingPlaceSave",)) for run in range(1, 6)
        ]
        self.assertIsNone(summarize.rows_for(historical)[0]["gates"]["readingPlaceSave"])

    def test_historical_merge_refusals_have_no_timing_or_space_gates(self):
        refused = [runner_line("merge", run, "refusedNoMergeRoom", True, None) for run in range(1, 6)]
        gates = gates_of(refused)
        for gate in (*summarize.PROVISIONAL_MS, "freeSpace"):
            self.assertIsNone(gates[gate], gate)
        self.assertTrue(gates["passingRuns"])
        self.assertTrue(gates["noFailures"])

    def test_an_unknown_scenario_is_an_error(self):
        with self.assertRaises(SystemExit) as failed:
            gates_of([runner_line("mystery", 1, "imported", True, None)])
        self.assertIn("mystery", str(failed.exception))

    def test_a_desktop_failed_line_counts_against_the_no_failure_gate(self):
        killed = runner_line("restore", 6, "processEnded", False, "it exited with 1 and printed no result")
        gates = gates_of(FIXTURE[:5] + [killed])
        self.assertFalse(gates["noFailures"], "a killed desktop run left the group clean")
        self.assertFalse(gates["passingRuns"], "a group with a killed desktop run passed")
        self.assertTrue(gates_of(FIXTURE[:5])["noFailures"])

    def test_a_desktop_setup_failure_counts_against_the_no_failure_gate(self):
        failed = runner_line("cold", 1, "setupFailed", False, "its setup restore did not import the file")
        self.assertFalse(gates_of([failed])["noFailures"], "a cold run whose setup failed left the group clean")

    def test_a_cold_group_refused_by_the_preview_limits_passes_without_timings(self):
        refused = [runner_line("cold", run, "refusedByPreviewLimits", True, COLD_REFUSAL_REASON) for run in range(1, 6)]
        gates = gates_of(refused)
        self.assertIsNone(gates["transaction"], "a cold open refused before the write was gated on one")
        self.assertIsNone(gates["coldStart"], "a cold open that never happened was gated on its speed")
        self.assertIsNone(gates["freeSpace"], "a run that wrote nothing was gated on free space")
        self.assertTrue(gates["passingRuns"], "a group of expected refusals did not pass")
        self.assertTrue(gates["noFailures"], "a group of expected refusals recorded a failure")


if __name__ == "__main__":
    unittest.main()
