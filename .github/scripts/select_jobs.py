"""Decides which CI jobs a change needs, the way GitHub's workflow path filters would.

    select_jobs.py --all              selects every job, for pushes to main and manual runs
    select_jobs.py <base> <head>      selects the jobs whose paths changed between two commits

It prints one `<job>=true` or `<job>=false` line per job, for $GITHUB_OUTPUT, and the changed paths
that selected each job on standard error. The Linux job always runs and is not listed here.
"""

import re
import subprocess
import sys

# Each list is read in order, as GitHub reads `paths`: a path counts when the last pattern that
# matches it does not start with `!`. `*` stays within one folder and `**` crosses folders.
PATHS = {
    "windows": [
        ".gitattributes",
        ".github/jvm-test-skips.txt",
        ".github/scripts/RenkanWindows.psm1",
        ".github/scripts/check_library_upgrade.py",
        ".github/scripts/check_test_shards.py",
        ".github/scripts/report_tests.py",
        ".github/scripts/select_jobs.py",
        ".github/windows-jvm-test-shard.txt",
        ".github/workflows/ci.yml",
        ".github/workflows/windows.yml",
        "androidApp/build.gradle.kts",
        "desktopApp/**",
        "gradle/**",
        "gradle.properties",
        "gradlew.bat",
        "*.gradle.kts",
        "shared/**",
    ],
    "apple": [
        ".gitattributes",
        ".github/scripts/report_tests.py",
        ".github/scripts/select_jobs.py",
        ".github/workflows/apple.yml",
        ".github/workflows/ci.yml",
        "androidApp/build.gradle.kts",
        "desktopApp/build.gradle.kts",
        "gradle/**",
        "gradle.properties",
        "gradlew",
        "*.gradle.kts",
        "iosApp/**",
        "shared/**",
        "!shared/src/androidDeviceTest/**",
        "!shared/src/androidHostTest/**",
        "!shared/src/androidMain/**",
        "!shared/src/capacityTest/**",
        "!shared/src/jvmAndAndroidMain/**",
        "!shared/src/jvmAndAndroidTest/**",
        "!shared/src/jvmMain/**",
        "!shared/src/jvmTest/**",
    ],
}


def pattern_regex(pattern: str) -> re.Pattern:
    parts = re.split(r"(\*\*|\*|\?)", pattern)
    wildcards = {"**": ".*", "*": "[^/]*", "?": "[^/]"}
    return re.compile("".join(wildcards.get(part, re.escape(part)) for part in parts) + r"\Z")


def counts(patterns: list[str], path: str) -> bool:
    counted = False
    for pattern in patterns:
        negated = pattern.startswith("!")
        if pattern_regex(pattern.removeprefix("!")).match(path):
            counted = not negated
    return counted


def select(paths: list[str]) -> dict[str, list[str]]:
    return {job: [path for path in paths if counts(patterns, path)] for job, patterns in PATHS.items()}


def changed_paths(base: str, head: str) -> list[str]:
    output = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", "-z", base, head],
        check=True, capture_output=True, text=True,
    ).stdout
    return [path for path in output.split("\0") if path]


def main(arguments: list[str]) -> int:
    if arguments == ["--all"]:
        selected = {job: True for job in PATHS}
        print("Every job runs.", file=sys.stderr)
    elif len(arguments) == 2:
        paths = changed_paths(*arguments)
        print(f"{len(paths)} paths changed between {arguments[0]} and {arguments[1]}.", file=sys.stderr)
        selected = {}
        for job, causes in select(paths).items():
            selected[job] = bool(causes)
            reason = f"because of {', '.join(causes[:5])}{' and more' if len(causes) > 5 else ''}" if causes else "skipped"
            print(f"{job}: {reason}", file=sys.stderr)
    else:
        print(__doc__, file=sys.stderr)
        return 2
    for job, run in selected.items():
        print(f"{job}={'true' if run else 'false'}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
