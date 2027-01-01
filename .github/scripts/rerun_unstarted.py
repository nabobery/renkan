"""Decides whether a failed run should be rerun because the only jobs that went wrong are jobs no runner took.

    rerun_unstarted.py --candidates < jobs.jsonl
    rerun_unstarted.py --annotations <folder> < jobs.jsonl
    rerun_unstarted.py --run < run.json

jobs.jsonl holds the first attempt's jobs, one JSON object per line, as
`gh api .../attempts/1/jobs --paginate --jq '.jobs[]'` prints them.

--candidates prints, one per line, the ID of each job shaped like one no runner took: cancelled, with no steps,
runner 0 and an empty runner name. A job cancelled while it waited in the queue, as when a matrix stops after
another of its jobs failed, has the same shape, so the shape alone is no proof. The workflow saves each
candidate's check run annotations in <folder>/<id>.jsonl, one JSON object per line.

--annotations prints `rerun=true` or `rerun=false`. A job counts as one no runner took only when it has that
shape and a failure annotation that says "The job was not acquired by Runner of type hosted". CI's Required
checks job fails whenever a job it needs did not pass, so it is left out only when that is all it did: it
failed, the step that reads the needed jobs' results passed, the step that fails because a needed job did not
pass is its one failed step, and every other step passed or was skipped. Any other failure of Required checks,
such as a failed setup, a failed read of the results, a timeout or a cancellation, or steps that cannot be
read, counts against a rerun. The run is rerun only when at least one counted job was unsuccessful and every
unsuccessful counted job is one no runner took.

--run reads the run as it is just before the rerun is asked for, and prints `current=true` only when it is
still completed, failed and on its first attempt, so a rerun someone started meanwhile is never rerun again.

Each fails, printing no decision, when its input is empty or not whole JSON.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path
from typing import Iterable

AGGREGATE = "Required checks"
AGGREGATE_READ = "Read the results of the needed jobs"
AGGREGATE_VERDICT = "Fail because a needed job did not pass"
NOT_ACQUIRED = "The job was not acquired by Runner of type hosted"


class UnreadableInput(Exception):
    pass


def is_int(value) -> bool:
    return type(value) is int


def shaped_unstarted(job: dict) -> bool:
    steps = job.get("steps")
    return (job.get("status") == "completed" and job.get("conclusion") == "cancelled"
            and isinstance(steps, list) and not steps
            and is_int(job.get("runner_id")) and job.get("runner_id") == 0 and job.get("runner_name") == ""
            and is_int(job.get("id")) and isinstance(job.get("check_run_url"), str)
            and job["check_run_url"].endswith(f"/check-runs/{job['id']}"))


def says_not_acquired(annotation) -> bool:
    return (isinstance(annotation, dict) and annotation.get("annotation_level") == "failure"
            and isinstance(annotation.get("message"), str) and annotation["message"].startswith(NOT_ACQUIRED))


def not_acquired(job: dict, annotations: dict[int, list]) -> bool:
    return shaped_unstarted(job) and any(says_not_acquired(each) for each in annotations.get(job["id"], []))


def unsuccessful(job: dict) -> bool:
    return job.get("conclusion") not in ("success", "skipped")


def finished(step: dict, *conclusions: str) -> bool:
    return step.get("status") == "completed" and step.get("conclusion") in conclusions


def failed_only_because_a_needed_job_did(job: dict) -> bool:
    steps = job.get("steps")
    if job.get("conclusion") != "failure" or not isinstance(steps, list):
        return False
    if not all(isinstance(step, dict) for step in steps):
        return False
    read = [step for step in steps if step.get("name") == AGGREGATE_READ]
    verdict = [step for step in steps if step.get("name") == AGGREGATE_VERDICT]
    others = [step for step in steps if step.get("name") not in (AGGREGATE_READ, AGGREGATE_VERDICT)]
    return (len(read) == 1 and finished(read[0], "success")
            and len(verdict) == 1 and finished(verdict[0], "failure")
            and all(finished(step, "success", "skipped") for step in others))


def rerun(jobs: list[dict], annotations: dict[int, list]) -> bool:
    counted = [job for job in jobs if job.get("name") != AGGREGATE or not failed_only_because_a_needed_job_did(job)]
    failed = [job for job in counted if unsuccessful(job)]
    return bool(failed) and all(not_acquired(job, annotations) for job in failed)


def still_current(run: dict) -> bool:
    attempt = run.get("run_attempt")
    return run.get("status") == "completed" and run.get("conclusion") == "failure" and is_int(attempt) and attempt == 1


def json_lines(lines: Iterable[str], what: str) -> list:
    try:
        return [json.loads(line) for line in lines if line.strip()]
    except json.JSONDecodeError as error:
        raise UnreadableInput(f"{what} is not whole: {error}") from error


def read_jobs(lines: Iterable[str]) -> list[dict]:
    jobs = json_lines(lines, "The job list")
    if not jobs:
        raise UnreadableInput("The job list is empty")
    if not all(isinstance(job, dict) for job in jobs):
        raise UnreadableInput("The job list holds something other than jobs")
    return jobs


def read_annotations(folder: Path, jobs: list[dict]) -> dict[int, list]:
    annotations: dict[int, list] = {}
    for job in jobs:
        if not shaped_unstarted(job):
            continue
        file = folder / f"{job['id']}.jsonl"
        if file.is_file():
            annotations[job["id"]] = json_lines(file.read_text().splitlines(), str(file))
    return annotations


def describe(job: dict, annotations: dict[int, list]) -> str:
    if not_acquired(job, annotations):
        state = "no runner took it"
    elif shaped_unstarted(job):
        state = "cancelled before it started, with no sign that no runner took it"
    else:
        state = "started"
    return f"{job.get('name')}: {job.get('conclusion')}, {state}"


def main(arguments: list[str], stdin) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--candidates", action="store_true")
    mode.add_argument("--annotations", type=Path)
    mode.add_argument("--run", action="store_true")
    options = parser.parse_args(arguments)
    try:
        if options.run:
            run = json.loads(stdin.read())
            if not isinstance(run, dict):
                raise UnreadableInput("The run is not an object")
            print(f"Run: {run.get('status')}, {run.get('conclusion')}, attempt {run.get('run_attempt')!r}",
                  file=sys.stderr)
            print(f"current={'true' if still_current(run) else 'false'}")
            return 0
        jobs = read_jobs(stdin)
        if options.candidates:
            for job in jobs:
                if shaped_unstarted(job):
                    print(job["id"])
            return 0
        annotations = read_annotations(options.annotations, jobs)
    except json.JSONDecodeError as error:
        print(f"::error::The run is not whole: {error}", file=sys.stderr)
        return 1
    except UnreadableInput as error:
        print(f"::error::{error}", file=sys.stderr)
        return 1
    for job in jobs:
        if unsuccessful(job):
            print(describe(job, annotations), file=sys.stderr)
    print(f"rerun={'true' if rerun(jobs, annotations) else 'false'}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], sys.stdin))
