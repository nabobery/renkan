"""Counts what the Windows integration test ran, by class, from Gradle's JUnit XML, and fails unless it ran whole.

    python windowsHost/junit_counts.py <results directory> <class that must run>...

Every test in those results is one that must run on Windows, so a run with no tests, a required class with none, a
skipped test or a failed one fails. The counts go to standard output and, in hosted CI, to the job summary.
"""
import html
import os
import sys
import xml.etree.ElementTree as ElementTree
from pathlib import Path


def counts(directory):
    """Maps each class to its tests, skipped and failed, as the JUnit XML below directory gives them."""
    found = {}
    for path in sorted(Path(directory).glob("TEST-*.xml")):
        suite = ElementTree.parse(path).getroot()
        name = suite.get("name", path.stem.removeprefix("TEST-"))
        tests, skipped = int(suite.get("tests", 0)), int(suite.get("skipped", 0))
        failed = int(suite.get("failures", 0)) + int(suite.get("errors", 0))
        previous = found.get(name, (0, 0, 0))
        found[name] = (previous[0] + tests, previous[1] + skipped, previous[2] + failed)
    return found


def problems(found, required):
    """Why the counts do not show a whole run, or nothing when they do."""
    reasons = []
    if sum(tests for tests, _, _ in found.values()) == 0:
        reasons.append("windowsTest ran no tests")
    for name in required:
        if found.get(name, (0, 0, 0))[0] == 0:
            reasons.append(f"{name} ran no tests")
    for name, (_, skipped, failed) in sorted(found.items()):
        if skipped:
            reasons.append(f"{name} skipped {skipped}")
        if failed:
            reasons.append(f"{name} failed {failed}")
    return reasons


def cell(value):
    return html.escape(" ".join(str(value).splitlines())).replace("|", "&#124;")


def summary(found, reasons):
    lines = ["## Windows helper integration test (hosted CI)", "", "| Class | Tests | Skipped | Failed |", "| --- | --- | --- | --- |"]
    for name, (tests, skipped, failed) in sorted(found.items()):
        lines.append(f"| {cell(name)} | {tests} | {skipped} | {failed} |")
    if not found:
        lines.append("| none | 0 | 0 | 0 |")
    lines.append("")
    lines.append("Result: " + ("PASS" if not reasons else "FAIL: " + cell("; ".join(reasons))))
    return "\n".join(lines) + "\n"


def main(arguments, environment):
    if not arguments:
        print(__doc__.strip(), file=sys.stderr)
        return 2
    found = counts(arguments[0])
    reasons = problems(found, arguments[1:])
    text = summary(found, reasons)
    print(text, end="")
    if environment.get("GITHUB_STEP_SUMMARY"):
        with open(environment["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as output:
            output.write(text + "\n")
    return 1 if reasons else 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:], os.environ))
