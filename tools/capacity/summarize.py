#!/usr/bin/env python3
"""Summarises capacity results into ledgers of each group, its timings and its provisional gates.

A group is one platform, heap class, scenario, shape and chapter count. Every gate holds only when every
run of its group holds it, since a gate asks what the worst run still costs. The figures are provisional:
they are what the harness measured, not what the app promises.
"""

import argparse
import json
import statistics
import sys

MIB = 1024 * 1024

TIMINGS = [
    "importWrite",
    "competingSave",
    "competingListing",
    "firstListing",
    "bookmarkRelist",
    "rescan",
    "mixedRescan",
    "localOnlyRescan",
    "localChapters",
    "reopen",
    "integrityCheck",
    "foreignKeyCheck",
]

PROVISIONAL_MS = {
    "transaction": ("importWrite", 2000),
    "competingSave": ("competingSave", 2000),
    "competingListing": ("competingListing", 2000),
    "firstListing": ("firstListing", 2000),
    "bookmarkRelist": ("bookmarkRelist", 1000),
    "coldStart": ("reopen", 5000),
    "disconnectedRescan": ("rescan", 5000),
}

JAVA_HEADROOM = 0.8
LEAST_RUNS = 5


def read_lines(paths):
    """Every result of [paths], and the file and line each came from when one cannot be read."""
    results = []
    for path in paths:
        with open(path, encoding="utf-8") as stream:
            for number, line in enumerate(stream, start=1):
                line = line.strip()
                if not line:
                    continue
                try:
                    results.append(json.loads(line))
                except json.JSONDecodeError as failed:
                    raise SystemExit(f"{path}:{number}: {failed}")
    return results


def key_of(result):
    return (
        result["platform"],
        int(result["heapClassMiB"]),
        result["scenario"],
        result["shape"],
        int(result["chapters"]),
    )


def grouped(results):
    groups = {}
    for result in results:
        groups.setdefault(key_of(result), []).append(result)
    return groups


def median_of(values):
    return statistics.median(values) if values else None


def worst_of(values):
    return max(values) if values else None


def millis(pair):
    """The median and worst of one timing, in milliseconds."""
    if pair is None:
        return "-"
    median, worst = pair
    return f"{number(median)}" if median == worst else f"{number(median)} / {number(worst)}"


def number(value):
    if value is None:
        return "-"
    if float(value).is_integer():
        return str(int(value))
    return f"{value:.1f}"


def mebibytes(pair):
    if pair is None:
        return "-"
    median, worst = pair
    return f"{median / MIB:.1f}" if median == worst else f"{median / MIB:.1f} / {worst / MIB:.1f}"


def mark(holds):
    if holds is None:
        return "n.a."
    return "pass" if holds else "fail"


def outcomes_of(runs):
    counts = {}
    for run in runs:
        counts[run["outcome"]] = counts.get(run["outcome"], 0) + 1
    return ", ".join(f"{name} x{count}" for name, count in sorted(counts.items()))


def measurements(runs):
    """What every run of one group measured: each timing, and the peaks above what the run took itself."""
    timings = {}
    for name in TIMINGS:
        found = [int(run["timings"][name]) for run in runs if name in run.get("timings", {})]
        timings[name] = (median_of(found), worst_of(found)) if found else None
    java = []
    native = []
    pages = []
    for run in runs:
        peak = run.get("memory", {}).get("all")
        if not peak:
            continue
        ballast = int(peak.get("ballastBytes") or run.get("ballastBytes") or 0)
        java.append(int(peak["javaPeak"]) - ballast)
        if peak.get("nativePeak") is not None:
            native.append(int(peak["nativePeak"]))
        if peak.get("pssOrRssPeak") is not None:
            pages.append(int(peak["pssOrRssPeak"]))
    memory = {
        "java": (median_of(java), worst_of(java)) if java else None,
        "native": (median_of(native), worst_of(native)) if native else None,
        "pages": (median_of(pages), worst_of(pages)) if pages else None,
    }
    return timings, memory


def gates_of(runs, timings, memory, heap_bytes):
    """Each provisional gate of one group, as True when every run holds it, False when one does not, or None."""
    gates = {}
    for name, (timing, limit) in PROVISIONAL_MS.items():
        found = timings.get(timing)
        gates[name] = None if found is None else found[1] <= limit
    gates["freeSpace"] = all(run.get("diskGate", {}).get("passed", False) for run in runs)
    # A class above the heap the run really had is not modelled, so its headroom has nothing to say.
    java = memory["java"]
    gates["javaHeadroom"] = None if java is None or heap_bytes > max(int(run["maxMemory"]) for run in runs) \
        else java[1] <= JAVA_HEADROOM * heap_bytes
    gates["nativeHeadroom"] = None
    gates["passingRuns"] = sum(1 for run in runs if run["passed"]) >= LEAST_RUNS
    return gates


def rows_for(results):
    rows = []
    for key, runs in sorted(grouped(results).items()):
        platform, heap, scenario, shape, chapters = key
        timings, memory = measurements(runs)
        gates = gates_of(runs, timings, memory, heap * MIB)
        rows.append(
            {
                "platform": platform,
                "heap": heap,
                "scenario": scenario,
                "shape": shape,
                "chapters": chapters,
                "runs": runs,
                "timings": timings,
                "memory": memory,
                "gates": gates,
            }
        )
    return rows


def ledger(rows):
    """One markdown section per platform: what ran, what it cost, and which gates it held."""
    out = []
    platforms = []
    for row in rows:
        if row["platform"] not in platforms:
            platforms.append(row["platform"])
    for platform in platforms:
        here = [row for row in rows if row["platform"] == platform]
        out.append(f"## {platform}")
        out.append("")
        out.append("| heap MiB | chapters | scenario | shape | runs | passed | outcomes |")
        out.append("| --- | --- | --- | --- | --- | --- | --- |")
        for row in here:
            passed = sum(1 for run in row["runs"] if run["passed"])
            out.append(
                f"| {row['heap']} | {row['chapters']} | {row['scenario']} | {row['shape']} | "
                f"{len(row['runs'])} | {passed} | {outcomes_of(row['runs'])} |"
            )
        out.append("")
        out.append("| heap MiB | chapters | scenario | shape | " + " | ".join(f"{name} ms" for name in TIMINGS) +
                   " | Java - ballast MiB | native MiB | PSS or RSS MiB |")
        out.append("| --- | --- | --- | --- | " + " | ".join("---" for _ in TIMINGS) + " | --- | --- | --- |")
        for row in here:
            cells = [f"{row['heap']}", f"{row['chapters']}", row["scenario"], row["shape"]]
            cells += [millis(row["timings"][name]) for name in TIMINGS]
            cells += [mebibytes(row["memory"]["java"]), mebibytes(row["memory"]["native"]), mebibytes(row["memory"]["pages"])]
            out.append("| " + " | ".join(cells) + " |")
        out.append("")
        gate_names = list(PROVISIONAL_MS) + ["freeSpace", "javaHeadroom", "nativeHeadroom", "passingRuns"]
        out.append("| heap MiB | chapters | scenario | shape | " + " | ".join(gate_names) + " |")
        out.append("| --- | --- | --- | --- | " + " | ".join("---" for _ in gate_names) + " |")
        for row in here:
            cells = [f"{row['heap']}", f"{row['chapters']}", row["scenario"], row["shape"]]
            cells += [mark(row["gates"][name]) for name in gate_names]
            out.append("| " + " | ".join(cells) + " |")
        out.append("")
    return out


def main(argv):
    parser = argparse.ArgumentParser(description="Summarise capacity results into ledgers and gates.")
    parser.add_argument("results", nargs="+", help="one or more results.jsonl files")
    parser.add_argument("--out", help="a file to write instead of the standard output")
    arguments = parser.parse_args(argv)
    rows = rows_for(read_lines(arguments.results))
    if not rows:
        raise SystemExit("no capacity result was read")
    text = "\n".join(ledger(rows)) + "\n"
    if arguments.out:
        with open(arguments.out, "w", encoding="utf-8") as stream:
            stream.write(text)
    else:
        sys.stdout.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
