"""Checks a JVM test run's skips against a baseline and, given shards, that they ran exactly its tests.

    check_test_shards.py --skips <baseline> --os <os> --inventory <unsharded results>
        [--shard-list <list>] [--shard-os <os> --shards <shard results>...]

Each results argument is a folder of JUnit XML files. The unsharded run is the inventory. The check fails
when a folder holds no XML files, and when:

- a run skips a test the baseline does not list for its operating system, or runs one the baseline lists;
- a test of the inventory ran in no shard, a shard ran a test the inventory lacks, two shards ran the same
  test, or a shard ran no tests;
- the shard list names a class the inventory lacks, or names one twice.
"""

import argparse
import sys
import xml.etree.ElementTree as ElementTree
from pathlib import Path
from typing import NamedTuple


class Run(NamedTuple):
    tests: dict[str, bool]
    """Every test case, as `class.name`, mapped to whether it was skipped."""
    classes: set[str]
    """The `classname` of every test case."""


def results(folder: Path) -> Run:
    files = sorted(folder.glob("*.xml"))
    if not files:
        raise ValueError(f"{folder} holds no JUnit XML files")
    tests: dict[str, bool] = {}
    classes: set[str] = set()
    for file in files:
        for case in ElementTree.parse(file).getroot().iter("testcase"):
            classname, name = case.get("classname"), case.get("name")
            if not classname or name is None:
                raise ValueError(f"{file} has a test case without a classname or a name")
            test = f"{classname}.{name}"
            if test in tests:
                raise ValueError(f"{test} appears twice in {folder}")
            tests[test] = case.find("skipped") is not None
            classes.add(classname)
    return Run(tests, classes)


def skip_baseline(file: Path) -> dict[str, set[str]]:
    """The baseline's tests per operating system. Every line needs an operating system, a test and a reason."""
    baseline: dict[str, set[str]] = {}
    for number, line in enumerate(file.read_text().splitlines(), start=1):
        if not line.strip() or line.startswith("#"):
            continue
        fields = line.split(maxsplit=2)
        if len(fields) < 3:
            raise ValueError(f"{file}:{number} needs an operating system, a test and why it skips")
        os, test, _ = fields
        if test in baseline.setdefault(os, set()):
            raise ValueError(f"{file}:{number} lists {test} twice for {os}")
        baseline[os].add(test)
    return baseline


def shard_list(file: Path) -> list[str]:
    names: list[str] = []
    for number, line in enumerate(file.read_text().splitlines(), start=1):
        name = line.strip()
        if not name or name.startswith("#"):
            continue
        if name in names:
            raise ValueError(f"{file}:{number} lists {name} twice")
        names.append(name)
    return names


def skip_problems(name: str, tests: dict[str, bool], expected: set[str]) -> list[str]:
    skipped = {test for test, was_skipped in tests.items() if was_skipped}
    found = [f"{test} skipped in {name}, but the skip baseline does not list it" for test in sorted(skipped - expected)]
    found += [f"{test} is in the skip baseline but did not skip in {name}; remove it from the baseline"
              for test in sorted(expected - skipped)]
    return found


def shard_problems(inventory: dict[str, bool], shards: list[tuple[str, dict[str, bool]]]) -> list[str]:
    found: list[str] = []
    ran: dict[str, str] = {}
    for name, tests in shards:
        if not tests:
            found.append(f"{name} ran no tests")
        for test in tests:
            if test in ran:
                found.append(f"{test} ran in {ran[test]} and in {name}")
            ran[test] = name
    missing = sorted(set(inventory) - set(ran))
    extra = sorted(set(ran) - set(inventory))
    found += [f"{test} ran in no shard" for test in missing]
    found += [f"{test} ran in {ran[test]} but not in the unsharded run" for test in extra]
    return found


def main(arguments: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--skips", type=Path, required=True)
    parser.add_argument("--os", required=True)
    parser.add_argument("--shard-list", type=Path)
    parser.add_argument("--shard-os")
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--shards", type=Path, nargs="+", default=[])
    options = parser.parse_args(arguments)
    if options.shards and not (options.shard_list and options.shard_os):
        parser.error("--shards needs --shard-list and --shard-os")

    try:
        baseline = skip_baseline(options.skips)
        inventory = results(options.inventory)
        shards = [(str(folder), results(folder)) for folder in options.shards]
        listed = shard_list(options.shard_list) if options.shard_list else []
    except ValueError as error:
        print(f"::error::{error}")
        return 1
    found = skip_problems(str(options.inventory), inventory.tests, baseline.get(options.os, set()))
    print(f"{options.inventory} ({options.os}): {len(inventory.tests)} tests in {len(inventory.classes)} classes, "
          f"{sum(inventory.tests.values())} skipped.")
    if shards:
        found += shard_problems(inventory.tests, [(name, run.tests) for name, run in shards])
        ran_in_shards = {test: skipped for _, run in shards for test, skipped in run.tests.items()}
        found += skip_problems(f"the {options.shard_os} shards", ran_in_shards, baseline.get(options.shard_os, set()))
        for name, run in shards:
            print(f"{name} ({options.shard_os}): {len(run.tests)} tests in {len(run.classes)} classes, "
                  f"{sum(run.tests.values())} skipped.")
    found += [f"{options.shard_list} names {name}, which is no test class of {options.inventory}"
              for name in listed if name not in inventory.classes]
    for problem in found:
        print(f"::error::{problem}")
    if found:
        print(f"The test runs do not match their baseline or each other: {len(found)} problems.")
        return 1
    print("Every skip is in the baseline" + (", and the shards together ran every test of the unsharded run exactly once."
                                             if options.shards else "."))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
