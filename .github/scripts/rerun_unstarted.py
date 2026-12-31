"""Decides whether a failed run should be rerun because only jobs that never started went wrong.

    gh api .../attempts/1/jobs --paginate --jq '.jobs[]' | rerun_unstarted.py

It reads the run's jobs, one JSON object per line, and prints `rerun=true` or `rerun=false`. It fails,
printing neither, when the list is empty or a line is not whole JSON. A job never
started when GitHub cancelled it before any runner took it: it has no steps and no runner. CI's Required
checks job fails whenever another job does, so it counts only when it never started itself. The run is
rerun only when at least one counted job was unsuccessful and every unsuccessful counted job never started.
"""

import json
import sys

AGGREGATE = "Required checks"


def never_started(job: dict) -> bool:
    steps = job.get("steps")
    return job.get("conclusion") == "cancelled" and isinstance(steps, list) and not steps and job.get("runner_id") == 0


def unsuccessful(job: dict) -> bool:
    return job.get("conclusion") not in ("success", "skipped")


def rerun(jobs: list[dict]) -> bool:
    counted = [job for job in jobs if job.get("name") != AGGREGATE or never_started(job)]
    failed = [job for job in counted if unsuccessful(job)]
    return bool(failed) and all(never_started(job) for job in failed)


def main(lines) -> int:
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


if __name__ == "__main__":
    sys.exit(main(sys.stdin))
