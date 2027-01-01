"""Decides whether Android lint can run after the Linux job's Test and build step.

    check_compiled.py --outcome <outcome of Test and build> <its Gradle log>

It prints `compiled=true` or `compiled=false`, for $GITHUB_OUTPUT, and why on standard error. Lint needs the
code to compile. When Test and build succeeded, everything compiled. When it failed, the code compiled only
if at least one task failed and every failed task is a test task, since any other failed task, such as a
compile, manifest, resource or packaging task, would fail lint on the same error again. A failure that names
no task, such as a configuration error, or a log that cannot be read counts as not compiled. After a
successful Test and build the log is not read.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

TEST_TASKS = {":shared:jvmTest", ":shared:testAndroidHostTest", ":androidApp:testDebugUnitTest"}
FAILED_TASK = re.compile(r"^> Task (\S+) FAILED$")


def compiled(outcome: str, log_file: Path) -> tuple[bool, str]:
    if outcome == "success":
        return True, "Test and build succeeded"
    try:
        log = log_file.read_text(errors="replace")
    except OSError as error:
        return False, f"Test and build failed and its log cannot be read: {error}"
    failed = [match.group(1) for line in log.splitlines() if (match := FAILED_TASK.match(line))]
    if not failed:
        return False, "Test and build failed without naming a failed task"
    others = [task for task in failed if task not in TEST_TASKS]
    if others:
        return False, f"Tasks other than tests failed: {', '.join(others)}"
    return True, f"Only test tasks failed: {', '.join(failed)}"


def main(arguments: list[str]) -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--outcome", required=True)
    parser.add_argument("log", type=Path)
    options = parser.parse_args(arguments)
    result, reason = compiled(options.outcome, options.log)
    print(reason, file=sys.stderr)
    print(f"compiled={'true' if result else 'false'}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
