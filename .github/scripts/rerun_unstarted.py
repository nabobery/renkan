"""Decides whether a failed run should be rerun because only jobs that never started went wrong.

    gh api .../attempts/1/jobs --paginate --jq '.jobs[]' | rerun_unstarted.py
    gh api .../runs/<id> | rerun_unstarted.py --run

With no option it reads the run's jobs, one JSON object per line, and prints `rerun=true` or `rerun=false`.
It fails, printing neither, when the list is empty or a line is not whole JSON. A job never started when
GitHub cancelled it before any runner took it: it has no steps and no runner. CI's Required checks job fails
whenever another job does, so it is left out only when that is all it did: it failed, and its one failed step
is the check that every needed job passed, with every other step passed or skipped. Required checks counts
as any other job when it never started, and when it started and went wrong in any other way or its steps
cannot be read. The run is rerun only when at least one counted job was unsuccessful and every unsuccessful
counted job never started.

With --run it reads the run itself, as it is just before the rerun is asked for, and prints `current=true`
only when the run is still completed, failed and on its first attempt, so a rerun someone started meanwhile
is never rerun on the first attempt's jobs. It fails, printing nothing, when the input is not whole JSON.
"""

import json
import sys

AGGREGATE = "Required checks"
AGGREGATE_CHECK = "Check that every needed job passed"


def never_started(job: dict) -> bool:
    steps = job.get("steps")
    return job.get("conclusion") == "cancelled" and isinstance(steps, list) and not steps and job.get("runner_id") == 0


def unsuccessful(job: dict) -> bool:
    return job.get("conclusion") not in ("success", "skipped")


def failed_only_on_other_jobs(job: dict) -> bool:
    steps = job.get("steps")
    if job.get("conclusion") != "failure" or not isinstance(steps, list) or not steps:
        return False
    if not all(isinstance(step, dict) for step in steps):
        return False
    failed = [step for step in steps if step.get("conclusion") not in ("success", "skipped")]
    return len(failed) == 1 and failed[0].get("name") == AGGREGATE_CHECK and failed[0].get("conclusion") == "failure"


def rerun(jobs: list[dict]) -> bool:
    counted = [job for job in jobs if job.get("name") != AGGREGATE or not failed_only_on_other_jobs(job)]
    failed = [job for job in counted if unsuccessful(job)]
    return bool(failed) and all(never_started(job) for job in failed)


def still_current(run: dict) -> bool:
    return run.get("status") == "completed" and run.get("conclusion") == "failure" and run.get("run_attempt") == 1


def decide_jobs(lines) -> int:
    try:
        jobs = [json.loads(line) for line in lines if line.strip()]
    except json.JSONDecodeError as error:
        print(f"::error::The job list is not whole: {error}", file=sys.stderr)
        return 1
    if not jobs:
        print("::error::The job list is empty", file=sys.stderr)
        return 1
    for job in jobs:
        if unsuccessful(job):
            state = "never started" if never_started(job) else "started"
            print(f"{job.get('name')}: {job.get('conclusion')}, {state}", file=sys.stderr)
    print(f"rerun={'true' if rerun(jobs) else 'false'}")
    return 0


def decide_run(text: str) -> int:
    try:
        run = json.loads(text)
    except json.JSONDecodeError as error:
        print(f"::error::The run is not whole: {error}", file=sys.stderr)
        return 1
    if not isinstance(run, dict):
        print("::error::The run is not an object", file=sys.stderr)
        return 1
    print(f"Run: {run.get('status')}, {run.get('conclusion')}, attempt {run.get('run_attempt')}", file=sys.stderr)
    print(f"current={'true' if still_current(run) else 'false'}")
    return 0


def main(arguments: list[str], stdin) -> int:
    if arguments == ["--run"]:
        return decide_run(stdin.read())
    if arguments:
        print(f"::error::Unknown arguments: {' '.join(arguments)}", file=sys.stderr)
        return 2
    return decide_jobs(stdin)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:], sys.stdin))
