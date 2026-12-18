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
):
    timings = {"importWrite": 900, "firstListing": first_listing, "bookmarkRelist": 400, "reopen": 1200}
    peak = {"javaPeak": java_peak, "ballastBytes": ballast, "pssOrRssPeak": java_peak + MIB}
    if native is not None:
        peak["nativePeak"] = native
    return {
        "platform": platform,
        "heapClassMiB": heap,
        "maxMemory": 512 * MIB,
        "productionAvailableBytes": 298 * MIB,
        "availableBytes": 298 * MIB,
        "mergeAllowanceBytes": 64 * MIB,
        "admissibleUnderCurrentAccounting": True,
        "ballastBytes": ballast,
        "memoryClassMiB": 256,
        "largeMemoryClassMiB": 512,
        "scenario": scenario,
        "shape": "uniform",
        "chapters": chapters,
        "seed": 1,
        "run": run,
        "outcome": "merged" if scenario == "merge" else "imported",
        "passed": True,
        "reason": None,
        "timings": timings,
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
        "checks": {},
    }


FIXTURE = [
    result("desktop", "restore", run, 3000 if run == 5 else 1000, 400 * MIB, 100 * MIB)
    for run in range(1, 6)
] + [result("android", "merge", 1, 1500, 200 * MIB, 0, native=48 * MIB, heap=256)]


class SummarizeTest(unittest.TestCase):

    def lines(self):
        with tempfile.NamedTemporaryFile("w", suffix=".jsonl", delete=False, encoding="utf-8") as stream:
            for line in FIXTURE:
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
        self.assertEqual("n.a.", gates["nativeHeadroom"], "native headroom is reported, not gated")
        self.assertEqual("pass", gates["javaHeadroom"])
        self.assertEqual("pass", gates["freeSpace"])
        self.assertEqual("pass", gates["passingRuns"])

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


if __name__ == "__main__":
    unittest.main()
