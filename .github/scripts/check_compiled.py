"""Decides whether Android lint can run after the Linux job's Test and build step.

    check_compiled.py --outcome <outcome of Test and build> <its Gradle log>

It prints `compiled=true` or `compiled=false`, for $GITHUB_OUTPUT, and why on standard error. Lint needs the
code to compile. When Test and build succeeded, everything compiled. When it failed, the code compiled only
if at least one task failed and every failed task is a test task, since any other failed task, such as a
compile, manifest, resource or packaging task, would fail lint on the same error again. A failure that names
no task, such as a configuration error, counts as not compiled.
"""

import argparse
import re
import sys
from pathlib import Path

TEST_TASKS = {":shared:jvmTest", ":shared:testAndroidHostTest", ":androidApp:testDebugUnitTest"}
FAILED_TASK = re.compile(r"^> Task (\S+) FAILED$")


def compiled(outcome: str, log: str) -> tuple[bool, str]:
    if outcome == "success":
        return True, "Test and build succeeded"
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
    log = options.log.read_text(errors="replace") if options.log.is_file() else ""
    result, reason = compiled(options.outcome, log)
    print(reason, file=sys.stderr)
    print(f"compiled={'true' if result else 'false'}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
