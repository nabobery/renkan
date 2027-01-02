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
    "readingPlaceSave",
    "postCommitPublication",
    "firstListing",
    "bookmarkRelist",
    "rescan",
    "mixedRescan",
    "localOnlyRescan",
    "controlSetup",
    "localChapters",
    "reopen",
    "integrityCheck",
    "foreignKeyCheck",
]

# What CapacityRun records for each scenario. A gate on a figure that the scenario does not record has
# nothing to say, and a scenario that records a figure has to record it in every run that passed.
RESTORE_FIGURES = [
    "importWrite",
    "competingSave",
    "readingPlaceSave",
    "postCommitPublication",
    "firstListing",
    "bookmarkRelist",
    "rescan",
    "reopen",
    "integrityCheck",
    "foreignKeyCheck",
]

MERGE_FIGURES = [
    "importWrite",
    "readingPlaceSave",
    "firstListing",
    "mixedRescan",
    "localOnlyRescan",
    "controlSetup",
    "localChapters",
    "reopen",
    "integrityCheck",
    "foreignKeyCheck",
]

# Merges measured before the harness timed a reading-place save during the write.
MEASURED_MERGE_FIGURES = [name for name in MERGE_FIGURES if name != "readingPlaceSave"]

REQUIRED_TIMINGS = {
    "restore": RESTORE_FIGURES,
    "cold": ["reopen", "integrityCheck", "foreignKeyCheck"],
    "merge": MERGE_FIGURES,
    "mergemeasured": MEASURED_MERGE_FIGURES,
    "rollback": ["importWrite", "reopen", "integrityCheck"],
    "nocapacity": ["reopen"],
    "overcap": ["reopen"],
}

PROVISIONAL_MS = {
    "transaction": ("importWrite", 2000),
    # A category save, standing in for a reader's save. readingPlaceSave times the save itself.
    "competingSave": ("competingSave", 2000),
    "readingPlaceSave": ("readingPlaceSave", 2000),
    "postCommitPublication": ("postCommitPublication", 2000),
    "firstListing": ("firstListing", 2000),
    "bookmarkRelist": ("bookmarkRelist", 1000),
    "coldStart": ("reopen", 5000),
    "disconnectedRescan": ("rescan", 5000),
}

MEMORY_GATES = ["freeSpace", "javaHeadroom", "nativeHeadroom"]
RUN_GATES = ["passingRuns", "noFailures"]
GATE_NAMES = list(PROVISIONAL_MS) + MEMORY_GATES + RUN_GATES

JAVA_HEADROOM = 0.8
LEAST_RUNS = 5

# No native budget is defined yet, so the gate can qualify nothing and says so rather than claiming a verdict.
UNDEFINED = "undefined"

# A run that was killed, timed out or crashed, or whose setup did not leave it a library, whatever else its
# line says.
FAILED_OUTCOMES = ("timedout", "failed", "processended", "setupfailed")

# An outcome that ends a group before anything it times was measured, so none of its timing or disk gates apply.
# Earlier runs reported refusedNoMergeRoom when the preview left no room for a comparison.
NO_MEASURE_OUTCOMES = ("refusedbypreviewlimits", "refusednomergeroom")


def scenario_of(result):
    """The scenario as the harness writes it, which is lowercase, so that one scenario has one key."""
    return str(result["scenario"]).lower()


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
        scenario_of(result),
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
    if holds == UNDEFINED:
        return UNDEFINED
    if holds is None:
        return "n.a."
    return "pass" if holds else "fail"


def outcomes_of(runs):
    counts = {}
    for run in runs:
        counts[run["outcome"]] = counts.get(run["outcome"], 0) + 1
    return ", ".join(f"{name} x{count}" for name, count in sorted(counts.items()))


def timing_of(run, name):
    timings = run.get("timings", {})
    if name == "postCommitPublication" and name not in timings:
        return timings.get("competingListing")
    return timings.get(name)


def measurements(runs):
    """What every run of one group measured: each timing, and the peaks above what the run took itself."""
    timings = {}
    for name in TIMINGS:
        found = [int(timing_of(run, name)) for run in runs if timing_of(run, name) is not None]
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


def timing_gate(runs, timing, limit, scenario):
    """Holds only when every run that passed measured [timing], inside [limit], where the scenario records it.

    A figure the scenario does not record has nothing to say, so its gate does not hold or fail. A figure
    the scenario records but a passing run does not is a gap in what the run measured, so the gate fails.
    """
    if timing not in REQUIRED_TIMINGS.get(scenario, ()):
        return None
    passing = [run for run in runs if run_passed(run)]
    if not passing:
        return False
    found = []
    for run in passing:
        value = timing_of(run, timing)
        if value is None:
            return False
        found.append(int(value))
    return max(found) <= limit


def run_passed(run):
    """Whether [run] passed. A foreground run passes only if its activity stayed on top, which older lines do not say."""
    if not run.get("passed"):
        return False
    if (run.get("normalHeap") or {}).get("foreground") is True:
        return (run.get("scheduling") or {}).get("stayedOnTop") is True
    return True


def passing_gate(runs):
    """At least [LEAST_RUNS] distinct runs passed, and every run that was performed passed."""
    passed = {int(run["run"]) for run in runs if run_passed(run)}
    return len(passed) >= LEAST_RUNS and all(run_passed(run) for run in runs)


def no_failures_gate(runs):
    """No run of the group was killed, timed out, crashed, or recorded a check that did not hold."""
    for run in runs:
        if not run_passed(run) or str(run.get("outcome")).lower() in FAILED_OUTCOMES:
            return False
        if any(held is not True for held in run.get("checks", {}).values()):
            return False
    return True


def gates_of(runs, memory, heap_bytes):
    """Each provisional gate of one group, as True when every run holds it, False when one does not, or None."""
    scenario = scenario_of(runs[0])
    if scenario not in REQUIRED_TIMINGS:
        raise SystemExit(f"unknown capacity scenario {scenario}: no figure of it is known to gate anything")
    before_writing = all(str(run.get("outcome")).lower() in NO_MEASURE_OUTCOMES for run in runs)
    gates = {}
    for name, (timing, limit) in PROVISIONAL_MS.items():
        gates[name] = None if before_writing else timing_gate(runs, timing, limit, scenario)
    gates["freeSpace"] = None if before_writing \
        else all(run.get("diskGate", {}).get("passed", False) for run in runs)
    # A class above the heap the run really had is not modelled, so its headroom has nothing to say.
    java = memory["java"]
    gates["javaHeadroom"] = None if java is None or any(heap_bytes > int(run["maxMemory"]) for run in runs) \
        else java[1] <= JAVA_HEADROOM * heap_bytes
    # No native budget is defined yet: the run reports what the native heap took, and the gate says nothing.
    gates["nativeHeadroom"] = UNDEFINED
    gates["passingRuns"] = passing_gate(runs)
    gates["noFailures"] = no_failures_gate(runs)
    return gates


def validate_normal_heap(results):
    labelled = next((run for run in results if "normalHeap" in run), None)
    if labelled is None:
        return None
    device = labelled["normalHeap"]
    if not isinstance(device, dict) or not all(device.get(key) for key in ("model", "api", "batch")):
        raise SystemExit("Expected one normal-heap batch with a model and API level")
    for run in results:
        if "normalHeap" not in run and run.get("platform") == "android" and run.get("passed") is False:
            if run.get("memory") or run.get("timings"):
                raise SystemExit("Measurements need the normal-heap device and batch")
            continue
        if run.get("platform") != "android" or run.get("normalHeap") != device:
            raise SystemExit("Summarise each normal-heap device and batch separately")
        heap = run["heapClassMiB"]
        if (heap <= 0 or run.get("memoryClassMiB") != heap or run.get("maxMemory") != heap * MIB
                or run.get("ballastBytes") != 0):
            raise SystemExit(f"Run {run['run']} did not use the regular Android heap")
        if not run["passed"]:
            continue
        peak = run.get("memory", {}).get("all", {})
        if peak.get("ballastBytes") != 0 or any(
            (peak.get(key) or 0) <= 0 for key in ("javaPeak", "nativePeak", "pssOrRssPeak")
        ):
            raise SystemExit(f"Run {run['run']} needs unadjusted Java, native and PSS peaks")
        if any(run.get(key) is None for key in ("previewShareBytes", "mergeShareBytes", "mergeReservedPeakBytes")):
            raise SystemExit(f"Run {run['run']} lacks backup budget measurements")
    return device


def rows_for(results):
    device = validate_normal_heap(results)
    profiling = any("sqliteProfile" in run for run in results)
    if profiling and any(
        "sqliteProfile" not in run and (run.get("passed") is not False or run.get("timings") or run.get("memory"))
        for run in results
    ):
        raise SystemExit("Summarise SQLite profiles and ordinary runs separately")
    rows = []
    for key, runs in sorted(grouped(results).items()):
        platform, heap, scenario, shape, chapters = key
        timings, memory = measurements(runs)
        gates = None if profiling else gates_of(runs, memory, heap * MIB)
        rows.append(
            {
                "platform": platform,
                "normalHeap": device,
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


def checked_profile(run):
    def numbers(data, keys, minimum=0):
        return isinstance(data, dict) and all(type(data.get(key)) is int and data[key] >= minimum for key in keys)

    profile = run["sqliteProfile"]
    cache = ("writeCacheBytes", "writeSamples", "listingCacheBytes", "listingSamples")
    statement = ("prepares", "steps", "prepareNanos", "stepNanos")
    if not (numbers(profile, cache, 1) and numbers(profile, ("beginNanos", "commitNanos", "otherNanos"))
            and numbers(run.get("timings"), ("importWrite",))
            and isinstance(profile.get("statements"), dict) and profile["statements"]
            and all(numbers(group, statement) for group in profile["statements"].values())):
        raise SystemExit(f"Incomplete SQLite profile for run {run['run']}")
    return profile


def sqlite_ledger(rows):
    out = ["### SQLite diagnostics (instrumented runs, no gate verdicts)", ""]
    for row in rows:
        for run in row["runs"]:
            out.append(f"#### {row['scenario']} {row['shape']}, {row['chapters']} chapters, "
                       f"{row['heap']} MiB, run {run['run']}, {run['outcome']}")
            out.append("")
            if not run["passed"] or not run.get("admitted"):
                out.extend(["Failed run" if not run["passed"] else "No import", ""])
                continue
            profile = checked_profile(run)
            out.append(f"Sampled cache maxima in bytes, write {profile['writeCacheBytes']} "
                       f"({profile['writeSamples']} samples), listing {profile['listingCacheBytes']} "
                       f"({profile['listingSamples']} samples).")
            out.append("")
            out.append(f"Write {run['timings']['importWrite']} ms, BEGIN {profile['beginNanos'] / 1e6:.1f} ms, "
                       f"COMMIT {profile['commitNanos'] / 1e6:.1f} ms, other {profile['otherNanos'] / 1e6:.1f} ms.")
            out.extend(["", "| statements | prepares | steps | prepare ms | step ms |", "| --- | --- | --- | --- | --- |"])
            for name, stats in profile["statements"].items():
                out.append(f"| {name} | {stats['prepares']} | {stats['steps']} | "
                           f"{stats['prepareNanos'] / 1e6:.1f} | {stats['stepNanos'] / 1e6:.1f} |")
            out.append("")
    return out


def ledger(rows):
    """One markdown section per platform: what ran, what it cost, and which gates it held."""
    out = []
    platforms = []
    for row in rows:
        if row["platform"] not in platforms:
            platforms.append(row["platform"])
    for platform in platforms:
        here = [row for row in rows if row["platform"] == platform]
        device = here[0]["normalHeap"]
        label = f" (normal heap, {device['model']}, API {device['api']}, {device['batch']})" if device else ""
        out.append(f"## {platform}{label}")
        out.append("")
        out.append("| heap MiB | chapters | scenario | shape | runs | passed | outcomes |")
        out.append("| --- | --- | --- | --- | --- | --- | --- |")
        for row in here:
            passed = sum(1 for run in row["runs"] if run_passed(run))
            out.append(
                f"| {row['heap']} | {row['chapters']} | {row['scenario']} | {row['shape']} | "
                f"{len(row['runs'])} | {passed} | {outcomes_of(row['runs'])} |"
            )
        out.append("")
        columns = ["heap MiB", "chapters", "scenario", "shape"] + [f"{name} ms" for name in TIMINGS]
        columns += ["Java - ballast MiB", "native MiB", "PSS or RSS MiB"]
        if device:
            columns += ["preview share MiB", "merge share MiB", "merge reserved peak MiB"]
        out.append("| " + " | ".join(columns) + " |")
        out.append("| " + " | ".join("---" for _ in columns) + " |")
        for row in here:
            cells = [f"{row['heap']}", f"{row['chapters']}", row["scenario"], row["shape"]]
            cells += [millis(row["timings"][name]) for name in TIMINGS]
            cells += [mebibytes(row["memory"]["java"]), mebibytes(row["memory"]["native"]), mebibytes(row["memory"]["pages"])]
            if device:
                for key in ("previewShareBytes", "mergeShareBytes", "mergeReservedPeakBytes"):
                    values = [run[key] for run in row["runs"] if run_passed(run)]
                    cells.append(f"{max(values) / MIB:.1f}" if values else "-")
            out.append("| " + " | ".join(cells) + " |")
        out.append("")
        if here[0]["gates"] is None:
            out.extend(sqlite_ledger(here))
            continue
        gate_names = GATE_NAMES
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
