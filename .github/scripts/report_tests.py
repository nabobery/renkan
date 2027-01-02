"""Writes a job's failed tests and its time against its budget to the job summary.

    report_tests.py --budget-minutes <minutes> [--started <epoch seconds>] <test results folder>...

Each folder is a Gradle test results folder, such as shared/build/test-results/jvmTest. For each failed
test it prints the source file and line the failure points at, its message, and one command that runs
that test alone. It only reports: the step that ran the tests decides whether the job fails, and a job
over its budget is named, not failed. It writes to $GITHUB_STEP_SUMMARY, or to standard output.
"""

from __future__ import annotations

import argparse
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree
from pathlib import Path

# A JVM frame names its file and line: `at app.renkan.reader.ReaderSessionTest.opens(ReaderSessionTest.kt:42)`.
# A Kotlin/Native frame names neither, so a failure on the simulator points at the test's file alone.
JVM_FRAME = re.compile(r"at ([\w$.]+)\.[\w$<>-]+\(([\w$-]+\.kt):(\d+)\)")

# The source sets whose tests each test task runs, most specific first. A file name that two source sets share
# is looked up in this order, so a JVM failure points at the JVM file and not the iOS one.
TASK_SOURCE_SETS = {
    "jvmTest": ["jvmTest", "capacityTest", "jvmAndAndroidTest", "jvmAndIosTest", "commonTest"],
    "testAndroidHostTest": ["androidHostTest", "jvmAndAndroidTest", "commonTest"],
    "iosSimulatorArm64Test": ["iosSimulatorArm64Test", "iosTest", "jvmAndIosTest", "commonTest"],
    "testDebugUnitTest": ["testDebug", "test"],
}


class Failure:
    def __init__(self, task: str, project: str, classname: str, name: str, message: str, location: str):
        self.task, self.project, self.classname, self.name = task, project, classname, name
        self.message, self.location = message, location

    def command(self) -> str:
        method = re.sub(r"\[[^\]]*\]$", "", self.name)
        return f"./gradlew :{self.project}:{self.task} --tests {shlex.quote(f'{self.classname}.{method}')}"


def tracked_sources(root: Path) -> list[str]:
    try:
        output = subprocess.run(["git", "ls-files", "*.kt"], cwd=root, check=True, capture_output=True, text=True).stdout
    except (OSError, subprocess.CalledProcessError):
        return []
    return output.splitlines()


def ranked(paths: list[str], project: str, task: str) -> list[str]:
    """[paths] with the project's files of the task's own source sets first, in the order the task names them."""
    source_sets = TASK_SOURCE_SETS.get(task, [])

    def rank(path: str) -> tuple[bool, int]:
        parts = path.split("/")
        source_set = parts[2] if len(parts) > 2 and parts[1] == "src" else ""
        order = source_sets.index(source_set) if source_set in source_sets else len(source_sets)
        return parts[0] != project, order

    return sorted(paths, key=rank)


def locate(trace: str, classname: str, sources: list[str], project: str, task: str) -> str:
    package = classname.rsplit(".", 1)[0].replace(".", "/")
    for frame in JVM_FRAME.finditer(trace):
        frame_class, file, line = frame.groups()
        if frame_class == classname or frame_class.startswith(classname + "$"):
            matches = ranked([path for path in sources if path.endswith(f"/{package}/{file}")], project, task)
            return f"{matches[0] if matches else file}:{line}"
    simple = classname.rsplit(".", 1)[-1].split("$")[0]
    matches = ranked([path for path in sources if path.endswith(f"/{package}/{simple}.kt")], project, task)
    return matches[0] if matches else classname


def code(text: str) -> str:
    """[text] as one Markdown code span, so the summary shows it as written and reads none of it as Markdown or HTML."""
    text = " ".join(text.split())
    fence = "`" * (max((len(run) for run in re.findall(r"`+", text)), default=0) + 1)
    if text.startswith("`") or text.endswith("`"):
        text = f" {text} "
    return f"{fence}{text}{fence}"


def failures(folder: Path, sources: list[str], root: Path) -> tuple[list[Failure], list[str]]:
    """The failed tests in [folder], and a line for each results file in it that is not whole XML."""
    task = folder.name
    try:
        project = folder.resolve().relative_to(root.resolve()).parts[0]
    except ValueError:
        project = "shared"
    found = []
    unreadable = []
    for file in sorted(folder.glob("*.xml")):
        try:
            cases = ElementTree.parse(file).getroot().iter("testcase")
        except ElementTree.ParseError as error:
            # A test JVM that died while writing leaves a cut-off file; the other files still report.
            unreadable.append(f"{file}: {error}")
            continue
        for case in cases:
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is None:
                continue
            trace = problem.text or ""
            message = (problem.get("message") or trace.strip().split("\n", 1)[0]).strip().split("\n", 1)[0]
            # Kotlin/Native puts the task's name in front of the class's.
            classname = case.get("classname", "").removeprefix(f"{task}.")
            name = case.get("name", "")
            location = locate(trace, classname, sources, project, task)
            found.append(Failure(task, project, classname, name, message[:300], location))
    return found, unreadable


def report(folders: list[Path], budget: float, started: float | None, root: Path) -> str:
    sources = tracked_sources(root)
    lines = []
    found = []
    unreadable = []
    for folder in folders:
        if folder.is_dir():
            failed, cut_off = failures(folder, sources, root)
            found += failed
            unreadable += cut_off
    if found:
        lines += [f"### {len(found)} failed test{'' if len(found) == 1 else 's'}", ""]
        for failure in found:
            lines += [
                f"- {code(failure.location)} {code(f'{failure.classname}.{failure.name}')}: {code(failure.message)}",
                f"  {code(failure.command())}",
            ]
        lines.append("")
    if unreadable:
        lines += ["### Results that could not be read", ""]
        lines += [f"- {code(line)}" for line in unreadable]
        lines.append("")
    if started is not None:
        minutes = (time.time() - started) / 60
        verdict = "over" if minutes > budget else "within"
        lines.append(f"The job's steps took {minutes:.1f} minutes, {verdict} its budget of {budget:g} minutes.")
    return "\n".join(lines) + "\n"


def main(arguments: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--budget-minutes", type=float, required=True)
    parser.add_argument("--started", type=float)
    parser.add_argument("folders", nargs="*", type=Path)
    options = parser.parse_args(arguments)
    text = report(options.folders, options.budget_minutes, options.started, Path.cwd())
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as output:
            output.write(text)
    print(text, end="")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
