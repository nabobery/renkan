#!/usr/bin/env python3
"""Fails when Renkan's tests gain a wait that depends on scheduling.

Scans the Kotlin files under shared/src/*Test/ for:

  sleep           Thread.sleep(...)
  spin            Thread.onSpinWait()
  timed-await     a statement that is only a timed .await(n, unit), whose result says whether the wait ran out
  reflection      getDeclaredField(...) or privateField(...)

Existing occurrences are listed in test_waits_baseline.txt beside this script, one per line as
path<TAB>kind<TAB>code, where code is the line with its indentation removed. A line may appear more than once. The
check fails on an occurrence the baseline does not list and on a baseline line the tree no longer has, so the
baseline only ever loses lines. See .agents/skills/renkan-concurrency-tests/SKILL.md for what to write instead.

  check_test_waits.py                     Checks the repository this script is in against its baseline.
  check_test_waits.py --root DIR          Checks DIR, with DIR/.github/scripts/test_waits_baseline.txt.
  check_test_waits.py --current           Prints what the tree holds in the baseline's format.
"""

import argparse
import re
import sys
from collections import Counter
from pathlib import Path

BASELINE_NAME = "test_waits_baseline.txt"
UNIT = r"(?:[\w.]+\.)?(?:NANOSECONDS|MICROSECONDS|MILLISECONDS|SECONDS|MINUTES|HOURS|DAYS)"
TIMED_AWAIT = re.compile(r"\.await\(\s*[^,()]+,\s*" + UNIT + r"\s*\)")
PATTERNS = (
    ("sleep", re.compile(r"\bThread\.sleep\(")),
    ("spin", re.compile(r"\bThread\.onSpinWait\(")),
    ("reflection", re.compile(r"\b(?:getDeclaredField|privateField)\(")),
)
# What may stand before a call whose value is then used, as an argument, an operand or an assignment.
USED_BEFORE = re.compile(r"(?:[(,=!+\-*/<>]|&&|\|\||\?:|\breturn)\s*$")
# What may follow such a call.
USED_AFTER = re.compile(r"^\s*(?:[),.]|&&|\|\||\?:|==|!=)")


def receiver_start(line, dot):
    """The index where the expression whose .await begins at [dot] starts, skipping brackets and safe calls."""
    i = dot
    depth = 0
    while i > 0:
        c = line[i - 1]
        if c in ")]":
            depth += 1
        elif c in "([":
            if depth == 0:
                break
            depth -= 1
        elif depth == 0 and not (c.isalnum() or c in "_.?!\"$"):
            break
        i -= 1
    return i


def discarded_timed_awaits(line):
    """How many timed awaits on [line] stand alone as statements, so that their result is dropped."""
    count = 0
    for match in TIMED_AWAIT.finditer(line):
        before = line[:receiver_start(line, match.start())]
        after = line[match.end():]
        if not USED_BEFORE.search(before) and not USED_AFTER.search(after):
            count += 1
    return count


def code_of(raw):
    """[raw] without its indentation, or None for a line that is only a comment."""
    stripped = raw.strip()
    if stripped.startswith(("//", "*", "/*")):
        return None
    return stripped


def occurrences(root):
    """Every occurrence under [root]'s test sources, as (path, kind, code), in file order."""
    found = []
    for path in sorted(root.glob("shared/src/*Test/**/*.kt")):
        relative = path.relative_to(root).as_posix()
        for raw in path.read_text(encoding="utf-8").splitlines():
            code = code_of(raw)
            if code is None:
                continue
            for kind, pattern in PATTERNS:
                found.extend((relative, kind, code) for _ in pattern.finditer(code))
            found.extend((relative, "timed-await", code) for _ in range(discarded_timed_awaits(code)))
    return found


def read_baseline(path):
    entries = Counter()
    if not path.exists():
        return entries
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        parts = line.split("\t", 2)
        if len(parts) != 3:
            raise SystemExit(f"{path}:{number}: expected path<TAB>kind<TAB>code, found {line!r}")
        entries[tuple(parts)] += 1
    return entries


def format_entry(entry):
    return "\t".join(entry)


def check(root, baseline_path):
    """The problems the tree under [root] has against [baseline_path], empty when it matches."""
    current = Counter(occurrences(root))
    baseline = read_baseline(baseline_path)
    problems = []
    for entry, count in sorted((current - baseline).items()):
        path, kind, code = entry
        problems.append(f"{path}: new {kind} wait ({count}x): {code}")
    for entry, count in sorted((baseline - current).items()):
        path, kind, code = entry
        problems.append(f"{baseline_path.name}: stale entry ({count}x), remove it: {format_entry(entry)}")
    return problems


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--current", action="store_true", help="print the tree's occurrences in the baseline's format")
    args = parser.parse_args(argv)
    root = args.root.resolve()
    if args.current:
        for entry in occurrences(root):
            print(format_entry(entry))
        return 0
    problems = check(root, root / ".github/scripts" / BASELINE_NAME)
    for problem in problems:
        print(problem, file=sys.stderr)
    if problems:
        print(
            "Wait on a signal instead; see .agents/skills/renkan-concurrency-tests/SKILL.md. "
            f"Remove stale lines from .github/scripts/{BASELINE_NAME}; never add to it.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
