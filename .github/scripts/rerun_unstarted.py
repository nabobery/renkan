"""Reruns a failed run's failed jobs once when the only jobs that went wrong are jobs no hosted runner took.

    rerun_unstarted.py --repo <owner/name> --run-id <id> --trusted-ci <default branch's ci.yml> [--dry-run]

It reads the run and its first attempt's jobs through `gh api`, prints `rerun=true` or `rerun=false` and why,
and with `rerun=true` asks `gh run rerun --failed`, unless --dry-run is given. It exits 1 with an error,
printing no decision and rerunning nothing, when gh fails or GitHub's answers cannot be read, and exits 1 with
an error when gh refuses the rerun. Names and values from GitHub are printed with their colons, percent signs
and line breaks encoded, so a job name cannot act as a workflow command.

A job counts as one no runner took only when it is cancelled with no steps, runner 0 and no runner name, and
its check run has a failure annotation that says "The job was not acquired by Runner of type hosted". A job
cancelled while it waited in the queue, as when a matrix stops after another of its jobs failed, has the same
shape, so the shape alone is no proof.

CI's Required checks job fails whenever a job it needs did not pass, so it is left out when that is all it
did. That holds only when all of these do:
- the run is CI's, from .github/workflows/ci.yml, and has exactly one Required checks job;
- the ci.yml the run used is byte for byte the default branch's. A push or merge queue run uses the file at
  its head commit. A pull request run uses the file at the merge commit that each workflow it calls names,
  with the ref refs/pull/<number>/merge of the pull request whose head the run tested;
- Required checks failed, its step that reads the needed jobs' results passed, its step that fails because a
  needed job did not pass is its one failed step, and every other step passed or was skipped.
Otherwise Required checks counts as any other job. So a ci.yml that is not the default branch's takes away
only this exemption: a run whose Required checks job is itself one no runner took, or that has no Required
checks job, is still judged job by job. The run is rerun only when at least one counted job was unsuccessful
and every unsuccessful counted job is one no runner took.

Just before it asks for the rerun, it reads the run again and reruns only while the run is completed, failed
and on its first attempt. A pull request run is rerun only while the one open pull request from its branch
is the same pull request as at the start and still has the head the run tested, since a rerun keeps the old
head and would cancel the newer head's run.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import urllib.parse
from pathlib import Path
from typing import Iterable

CI_NAME = "CI"
CI_PATH = ".github/workflows/ci.yml"
AGGREGATE = "Required checks"
AGGREGATE_READ = "Read the results of the needed jobs"
AGGREGATE_VERDICT = "Fail because a needed job did not pass"
NOT_ACQUIRED = "The job was not acquired by Runner of type hosted"
COMMIT = re.compile(r"[0-9a-f]{40}\Z")


class UnreadableInput(Exception):
    pass


class GitHubError(Exception):
    pass


def neutral(value) -> str:
    """A value from GitHub as text the runner cannot take for a workflow command."""
    return str(value).replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A").replace(":", "%3A")


def command_data(text: str) -> str:
    """Text escaped as the runner expects a workflow command's message to be."""
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")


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


def is_ci(run: dict) -> bool:
    return run.get("name") == CI_NAME and run.get("path") == CI_PATH


def exemptable_aggregate(run: dict, jobs: list[dict]) -> dict | None:
    """The one Required checks job of a CI run, when its steps show it failed only on the needed jobs."""
    aggregates = [job for job in jobs if job.get("name") == AGGREGATE]
    if not is_ci(run) or len(aggregates) != 1 or not failed_only_because_a_needed_job_did(aggregates[0]):
        return None
    return aggregates[0]


def rerun(jobs: list[dict], annotations: dict[int, list], exempt: dict | None = None) -> bool:
    counted = [job for job in jobs if job is not exempt]
    failed = [job for job in counted if unsuccessful(job)]
    return bool(failed) and all(not_acquired(job, annotations) for job in failed)


def still_current(run: dict) -> bool:
    attempt = run.get("run_attempt")
    return run.get("status") == "completed" and run.get("conclusion") == "failure" and is_int(attempt) and attempt == 1


def pull_request_head(run: dict) -> tuple[str, str] | None:
    """The owner and branch a pull request run's head came from."""
    repository = run.get("head_repository")
    owner = repository.get("owner") if isinstance(repository, dict) else None
    login = owner.get("login") if isinstance(owner, dict) else None
    branch = run.get("head_branch")
    if not isinstance(login, str) or not login or not isinstance(branch, str) or not branch:
        return None
    return login, branch


def tested_pull(run: dict, pulls: list, repo: str) -> int | None:
    """The number of the one open pull request from the run's branch, when its head is still the run's head."""
    repository = run.get("head_repository")
    if not isinstance(repository, dict) or len(pulls) != 1 or not isinstance(pulls[0], dict):
        return None
    pull = pulls[0]
    head = pull.get("head") if isinstance(pull.get("head"), dict) else {}
    base = pull.get("base") if isinstance(pull.get("base"), dict) else {}
    head_repo = head.get("repo") if isinstance(head.get("repo"), dict) else {}
    base_repo = base.get("repo") if isinstance(base.get("repo"), dict) else {}
    if (pull.get("state") == "open" and is_int(pull.get("number"))
            and isinstance(run.get("head_sha"), str) and head.get("sha") == run["head_sha"]
            and head.get("ref") == run.get("head_branch")
            and head_repo.get("full_name") == repository.get("full_name") and base_repo.get("full_name") == repo):
        return pull["number"]
    return None


def definition_commit(run: dict, pull: int | None) -> str | None:
    """The commit whose ci.yml the run used."""
    event = run.get("event")
    if event in ("push", "merge_group"):
        sha = run.get("head_sha")
        return sha if isinstance(sha, str) and COMMIT.match(sha) else None
    if event != "pull_request" or pull is None:
        return None
    references = run.get("referenced_workflows")
    if not isinstance(references, list) or not references or not all(isinstance(each, dict) for each in references):
        return None
    shas = {each.get("sha") for each in references}
    refs = {each.get("ref") for each in references}
    if refs != {f"refs/pull/{pull}/merge"} or len(shas) != 1:
        return None
    sha = shas.pop()
    return sha if isinstance(sha, str) and COMMIT.match(sha) else None


def json_lines(lines: Iterable[str], what: str) -> list:
    try:
        return [json.loads(line) for line in lines if line.strip()]
    except json.JSONDecodeError as error:
        raise UnreadableInput(f"{what} is not whole: {error}") from error


class GitHub:
    def __init__(self, repo: str):
        self.repo = repo

    def _gh(self, *arguments: str) -> bytes:
        result = subprocess.run(["gh", *arguments], stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if result.returncode != 0:
            reason = result.stderr.decode(errors="replace").strip() or f"exit status {result.returncode}"
            raise GitHubError(f"gh {' '.join(arguments)} failed: {reason}")
        return result.stdout

    def _api(self, *arguments: str) -> bytes:
        return self._gh("api", *arguments)

    def _lines(self, path: str, jq: str, what: str) -> list:
        return json_lines(self._api(path, "--paginate", "--jq", jq).decode().splitlines(), what)

    def run(self, run_id: int) -> object:
        try:
            return json.loads(self._api(f"repos/{self.repo}/actions/runs/{run_id}"))
        except json.JSONDecodeError as error:
            raise UnreadableInput(f"The run is not whole: {error}") from error

    def jobs(self, run_id: int) -> list:
        return self._lines(f"repos/{self.repo}/actions/runs/{run_id}/attempts/1/jobs", ".jobs[]", "The job list")

    def annotations(self, check_run_id: int) -> list:
        return self._lines(f"repos/{self.repo}/check-runs/{check_run_id}/annotations", ".[]",
                           f"The annotations of {check_run_id}")

    def open_pulls(self, owner: str, branch: str) -> list:
        head = urllib.parse.quote(f"{owner}:{branch}", safe="")
        return self._lines(f"repos/{self.repo}/pulls?state=open&head={head}&per_page=100", ".[]",
                           "The pull request list")

    def file(self, path: str, sha: str) -> bytes:
        return self._api("-H", "Accept: application/vnd.github.raw", f"repos/{self.repo}/contents/{path}?ref={sha}")

    def rerun_failed(self, run_id: int) -> None:
        self._gh("run", "rerun", str(run_id), "--repo", self.repo, "--failed")


def say(message: str) -> None:
    print(message, file=sys.stderr)


def describe(job: dict, annotations: dict[int, list]) -> str:
    if not_acquired(job, annotations):
        state = "no runner took it"
    elif shaped_unstarted(job):
        state = "cancelled before it started, with no sign that no runner took it"
    else:
        state = "started"
    return f"{neutral(job.get('name'))}: {neutral(job.get('conclusion'))}, {state}"


def read_run(github, run_id: int) -> dict:
    run = github.run(run_id)
    if not isinstance(run, dict):
        raise UnreadableInput("The run is not an object")
    return run


def current_pull(github, run: dict, repo: str) -> int | None:
    head = pull_request_head(run)
    if head is None:
        say("The run names no branch its pull request came from")
        return None
    number = tested_pull(run, github.open_pulls(*head), repo)
    if number is None:
        say(f"No one open pull request from {neutral(head[0])} {neutral(head[1])} still has the run's head "
            f"{neutral(run.get('head_sha'))}")
    return number


def trusted_exemption(github, run: dict, jobs: list[dict], trusted_ci: bytes, pull: int | None) -> dict | None:
    """The Required checks job to leave out, or None to count it as any other job, which is all a ci.yml that
    is not the default branch's changes."""
    aggregate = exemptable_aggregate(run, jobs)
    if aggregate is None:
        return None
    sha = definition_commit(run, pull)
    if sha is None:
        say(f"{AGGREGATE} counts: cannot tell which commit's {CI_PATH} the run used")
        return None
    if github.file(CI_PATH, sha) != trusted_ci:
        say(f"{AGGREGATE} counts: {CI_PATH} at {sha} is not the default branch's")
        return None
    say(f"{AGGREGATE} is left out: it failed only because a needed job did not pass, under {CI_PATH} at {sha}")
    return aggregate


def decide(github, repo: str, run_id: int, trusted_ci: bytes) -> bool:
    run = read_run(github, run_id)
    jobs = github.jobs(run_id)
    if not jobs:
        raise UnreadableInput("The job list is empty")
    if not all(isinstance(job, dict) for job in jobs):
        raise UnreadableInput("The job list holds something other than jobs")
    annotations = {job["id"]: github.annotations(job["id"]) for job in jobs if shaped_unstarted(job)}
    for job in jobs:
        if unsuccessful(job):
            say(describe(job, annotations))
    if not any(not_acquired(job, annotations) for job in jobs):
        return False
    pull = None
    if run.get("event") == "pull_request":
        pull = current_pull(github, run, repo)
        if pull is None:
            return False
    if not rerun(jobs, annotations, trusted_exemption(github, run, jobs, trusted_ci, pull)):
        return False
    current = read_run(github, run_id)
    say(f"Run: {neutral(current.get('status'))}, {neutral(current.get('conclusion'))}, "
        f"attempt {neutral(repr(current.get('run_attempt')))}")
    if not still_current(current) or current.get("event") != run.get("event"):
        return False
    if pull is None:
        return True
    now = current_pull(github, current, repo)
    if now != pull:
        say(f"The run tested pull request {pull}, and the open pull request at its head is now {neutral(now)}")
        return False
    return True


def main(arguments: list[str], github_factory=GitHub) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repo", required=True)
    parser.add_argument("--run-id", type=int, required=True)
    parser.add_argument("--trusted-ci", type=Path, required=True)
    parser.add_argument("--dry-run", action="store_true")
    options = parser.parse_args(arguments)
    github = github_factory(options.repo)
    try:
        decision = decide(github, options.repo, options.run_id, options.trusted_ci.read_bytes())
        print(f"rerun={'true' if decision else 'false'}", flush=True)
        if decision and not options.dry_run:
            github.rerun_failed(options.run_id)
    except (UnreadableInput, GitHubError, OSError) as error:
        print(f"::error::{command_data(str(error))}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
