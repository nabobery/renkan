from __future__ import annotations

import contextlib
import copy
import io
import json
import os
import base64
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from rerun_unstarted import (AGGREGATE, AGGREGATE_READ, AGGREGATE_VERDICT, CI_PATH, GitHub, GitHubError,
                             UnreadableInput, definition_commit, exemptable_aggregate, main, pull_identity, rerun,
                             still_current, tested_pull)

CI = Path(__file__).resolve().parent.parent / "workflows" / "ci.yml"
REPO = "owner/repo"
HEAD = "a" * 40
MERGE = "b" * 40
OTHER = "c" * 40

READ = AGGREGATE_READ
VERDICT = AGGREGATE_VERDICT
NOT_ACQUIRED = {"annotation_level": "failure", "title": "",
                "message": "The job was not acquired by Runner of type hosted even after multiple attempts"}
MATRIX_STOPPED = {"annotation_level": "failure", "title": "",
                  "message": 'The strategy configuration was canceled because "macos.x86_64_macos-15-intel" failed'}
QUEUE_NOTICE = {"annotation_level": "notice", "title": "",
                "message": "Due to capacity constraints, jobs targeting macOS arm64 runners may experience longer "
                           "queue times."}

ids = iter(range(1000, 100000))


def step(name: str, conclusion: str | None, status: str = "completed") -> dict:
    return {"name": name, "status": status, "conclusion": conclusion}


def job(name: str, conclusion: str, steps: list[dict] | None = None) -> dict:
    number = next(ids)
    return {"id": number, "name": name, "status": "completed", "conclusion": conclusion,
            "check_run_url": f"https://api.github.com/repos/{REPO}/check-runs/{number}",
            "runner_id": 7, "runner_name": "GitHub Actions 7", "labels": ["ubuntu-24.04"],
            "steps": [step("Set up job", "success"), step("Complete job", "success")] if steps is None else steps}


def unstarted(name: str = "Apple / iOS simulator build and test") -> dict:
    shaped = job(name, "cancelled", steps=[])
    shaped.update(runner_id=0, runner_name="", runner_group_name="", labels=["macos-26"])
    return shaped


def required(conclusion: str = "failure", steps: list[dict] | None = None) -> dict:
    if steps is None:
        steps = [step("Set up job", "success"), step(READ, "success"), step(VERDICT, "failure"),
                 step("Check out the scripts", "skipped"), step("Download the Linux JVM test results", "skipped"),
                 step("Check the JVM test skips and the Windows shards", "skipped"), step("Complete job", "success")]
    return job(AGGREGATE, conclusion, steps=steps)


def took_by_no_runner(*jobs: dict) -> dict[int, list]:
    return {each["id"]: [NOT_ACQUIRED, QUEUE_NOTICE] for each in jobs}


def ci_run(event: str = "pull_request", **changes) -> dict:
    ref = "refs/pull/12/merge" if event == "pull_request" else "refs/heads/main"
    sha = MERGE if event == "pull_request" else HEAD
    run = {"id": 5, "name": "CI", "path": CI_PATH, "event": event, "status": "completed", "conclusion": "failure",
           "pull_requests": [{"number": 12}] if event == "pull_request" else [],
           "run_attempt": 1, "head_sha": HEAD, "head_branch": "feature" if event == "pull_request" else "main",
           "head_repository": {"full_name": REPO, "owner": {"login": "owner"}},
           "referenced_workflows": [{"path": f"{REPO}/.github/workflows/apple.yml@{sha}", "ref": ref, "sha": sha},
                                    {"path": f"{REPO}/.github/workflows/windows.yml@{sha}", "ref": ref, "sha": sha}]}
    run.update(changes)
    return run


def pull(number: int = 12, sha: str = HEAD, **changes) -> dict:
    found = {"number": number, "state": "open", "head": {"sha": sha, "ref": "feature", "repo": {"full_name": REPO}},
             "base": {"repo": {"full_name": REPO}}}
    found.update(changes)
    return found


class FakeGitHub:
    def __init__(self, runs: list[dict], jobs: list, annotations: dict[int, list] | None = None,
                 pulls: list[list] | None = None, files: dict[str, bytes] | None = None):
        self.runs = list(runs)
        self.job_list = jobs
        self.annotation_lists = annotations or {}
        self.pull_lists = [[pull()]] * 3 if pulls is None else list(pulls)
        self.files = files if files is not None else {MERGE: TRUSTED, HEAD: TRUSTED}
        self.reruns: list[int] = []
        self.pull_reads: list[tuple[str, str]] = []

    def run(self, run_id: int) -> object:
        return self.runs.pop(0) if len(self.runs) > 1 else self.runs[0]

    def jobs(self, run_id: int) -> list:
        return self.job_list

    def annotations(self, check_run_id: int) -> list:
        return self.annotation_lists.get(check_run_id, [])

    def open_pulls(self, owner: str, branch: str) -> list:
        self.pull_reads.append((owner, branch))
        return self.pull_lists.pop(0) if len(self.pull_lists) > 1 else self.pull_lists[0]

    def file(self, path: str, sha: str) -> bytes | None:
        return self.files.get(sha) if path == CI_PATH else None

    def rerun_failed(self, run_id: int) -> None:
        self.reruns.append(run_id)


TRUSTED = b"name: CI\njobs:\n  required:\n    name: Required checks\n"


class NotAcquiredTest(unittest.TestCase):
    def test_a_job_no_runner_took_is_rerun(self):
        apple = unstarted()
        self.assertTrue(rerun([job("Build and test", "success"), apple], took_by_no_runner(apple)))

    def test_a_started_macos_job_that_failed_is_not_rerun(self):
        apple = job("Apple / iOS simulator build and test", "failure",
                    steps=[step("Set up job", "success"), step("Run the shared tests on Kotlin/Native", "failure"),
                           step("Complete job", "success")])
        apple["labels"] = ["macos-26"]
        self.assertFalse(rerun([job("Build and test", "success"), apple], took_by_no_runner(apple)))

    def test_a_job_shaped_like_one_no_runner_took_needs_the_annotation_to_say_so(self):
        for case, annotations in {"no annotations": [], "queue notice only": [QUEUE_NOTICE],
                                  "matrix stopped": [MATRIX_STOPPED, QUEUE_NOTICE],
                                  "notice saying it": [dict(NOT_ACQUIRED, annotation_level="notice")],
                                  "not an object": [NOT_ACQUIRED["message"]]}.items():
            with self.subTest(case=case):
                apple = unstarted()
                self.assertFalse(rerun([apple], {apple["id"]: annotations}))
        self.assertFalse(rerun([unstarted()], {}))

    def test_a_job_with_the_annotation_but_another_shape_is_not_rerun(self):
        changes = {"started": {"steps": [step("Set up job", "success")]}, "has a runner": {"runner_id": 9},
                   "runner named": {"runner_name": "GitHub Actions 9"}, "failed": {"conclusion": "failure"},
                   "not completed": {"status": "in_progress"}, "steps missing": {"steps": None},
                   "boolean runner": {"runner_id": False}, "another check run": {"check_run_url": "/check-runs/1"},
                   "no check run": {"check_run_url": None}}
        for case, change in changes.items():
            with self.subTest(case=case):
                apple = unstarted()
                apple.update(change)
                self.assertFalse(rerun([apple], took_by_no_runner(apple)))

    def test_a_job_no_runner_took_beside_a_started_failure_is_not_rerun(self):
        apple = unstarted()
        self.assertFalse(rerun([job("Build and test", "failure"), apple], took_by_no_runner(apple)))

    def test_a_job_no_runner_took_beside_one_that_timed_out_or_has_no_conclusion_is_not_rerun(self):
        for conclusion in ["timed_out", None, "action_required", "neutral", "stale"]:
            with self.subTest(conclusion=conclusion):
                apple = unstarted()
                self.assertFalse(rerun([job("Build and test", conclusion), apple], took_by_no_runner(apple)))

    def test_a_queued_job_cancelled_because_its_matrix_stopped_is_not_rerun(self):
        arm = unstarted("macOS DMG (arm64)")
        intel = job("macOS DMG (x86_64)", "failure",
                    steps=[step("Set up job", "success"), step("Check the signature and Gatekeeper's verdict", "failure")])
        self.assertFalse(rerun([arm, intel], {arm["id"]: [MATRIX_STOPPED, QUEUE_NOTICE]}))

    def test_a_run_whose_jobs_all_passed_is_not_rerun(self):
        jobs = [job("Build and test", "success"), job("Windows / JVM tests (1 of 2)", "skipped"),
                job(AGGREGATE, "success")]
        self.assertFalse(rerun(jobs, {}))

    def test_required_checks_counts_unless_it_is_left_out(self):
        apple, aggregate = unstarted(), required()
        self.assertFalse(rerun([apple, aggregate], took_by_no_runner(apple)))
        self.assertTrue(rerun([apple, aggregate], took_by_no_runner(apple), aggregate))


class RequiredChecksStepsTest(unittest.TestCase):
    def exempt(self, aggregate: dict) -> bool:
        jobs = [job("Select jobs", "success"), job("Build and test", "success"), unstarted(), aggregate]
        return exemptable_aggregate(ci_run(), jobs) is aggregate

    def test_required_checks_failing_because_a_needed_job_did_not_pass_is_left_out(self):
        self.assertTrue(self.exempt(required()))

    def test_required_checks_whose_read_of_the_results_failed_counts(self):
        cases = {
            "jq missing, exit 127": [step("Set up job", "success"), step(READ, "failure"), step(VERDICT, "skipped"),
                                     step("Complete job", "success")],
            "selection unreadable, verdict ran": [step("Set up job", "success"), step(READ, "failure"),
                                                  step(VERDICT, "failure"), step("Complete job", "success")],
            "read skipped": [step("Set up job", "success"), step(READ, "skipped"), step(VERDICT, "failure"),
                             step("Complete job", "success")],
            "read missing": [step("Set up job", "success"), step(VERDICT, "failure"), step("Complete job", "success")],
            "read cancelled": [step("Set up job", "success"), step(READ, "cancelled"), step(VERDICT, "skipped")],
            "read twice": [step("Set up job", "success"), step(READ, "success"), step(READ, "failure"),
                           step(VERDICT, "failure")],
        }
        for case, steps in cases.items():
            with self.subTest(case=case):
                self.assertFalse(self.exempt(required(steps=steps)))

    def test_required_checks_that_went_wrong_in_another_way_counts(self):
        cases = {
            "setup failed": required(steps=[step("Set up job", "failure"), step(READ, "skipped"),
                                            step(VERDICT, "skipped"), step("Complete job", "success")]),
            "shard check failed": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                                  step(VERDICT, "skipped"),
                                                  step("Check the JVM test skips and the Windows shards", "failure"),
                                                  step("Complete job", "success")]),
            "verdict and another step failed": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                                               step(VERDICT, "failure"),
                                                               step("Complete job", "failure")]),
            "timed out in the verdict": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                                        step(VERDICT, "cancelled")]),
            "timed out in the read": required(steps=[step("Set up job", "success"), step(READ, "cancelled"),
                                                     step(VERDICT, "skipped")]),
            "timed out": required(conclusion="timed_out"),
            "cancelled": required(conclusion="cancelled"),
            "cancelled in the verdict": required(conclusion="cancelled", steps=[
                step("Set up job", "success"), step(READ, "success"), step(VERDICT, "cancelled")]),
            "verdict still running": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                                     step(VERDICT, None, status="in_progress")]),
            "verdict passed": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                              step(VERDICT, "success"), step("Complete job", "failure")]),
            "verdict twice": required(steps=[step("Set up job", "success"), step(READ, "success"),
                                             step(VERDICT, "failure"), step(VERDICT, "failure")]),
            "not completed": dict(required(), status="in_progress"),
            "status missing": {key: value for key, value in required().items() if key != "status"},
        }
        for case, aggregate in cases.items():
            with self.subTest(case=case):
                self.assertFalse(self.exempt(aggregate))

    def test_required_checks_whose_steps_cannot_be_read_counts(self):
        for steps in [None, [], "steps", [READ, VERDICT], [step(READ, "success"), {"name": VERDICT}],
                      [step(READ, "success"), {"name": VERDICT, "conclusion": "failure"}]]:
            with self.subTest(steps=steps):
                aggregate = required()
                aggregate["steps"] = steps
                self.assertFalse(self.exempt(aggregate))
        aggregate = required()
        del aggregate["steps"]
        self.assertFalse(self.exempt(aggregate))

    def test_two_required_checks_jobs_are_never_left_out(self):
        first, second = required(), required()
        self.assertIsNone(exemptable_aggregate(ci_run(), [unstarted(), first, second]))

    def test_required_checks_of_another_workflow_is_never_left_out(self):
        for case, run in {"Apple": ci_run(name="Apple", path=".github/workflows/apple.yml"),
                          "Desktop release": ci_run(name="Desktop release", path=".github/workflows/desktop-release.yml"),
                          "named CI at another path": ci_run(path=".github/workflows/other.yml"),
                          "ci.yml renamed": ci_run(name="Checks")}.items():
            with self.subTest(case=case):
                self.assertIsNone(exemptable_aggregate(run, [unstarted(), required()]))


class DefinitionCommitTest(unittest.TestCase):
    def test_a_pull_request_run_used_the_merge_commit_its_called_workflows_name(self):
        self.assertEqual(MERGE, definition_commit(ci_run(), 12, REPO))

    def test_a_push_run_used_its_head(self):
        self.assertEqual(HEAD, definition_commit(ci_run("push"), None, REPO))

    def test_a_merge_queue_run_has_none_while_no_merge_queue_is_in_use(self):
        self.assertIsNone(definition_commit(ci_run("merge_group"), None, REPO))

    def test_a_pull_request_run_whose_merge_commit_is_unclear_has_none(self):
        run = ci_run()
        cases = {
            "no pull request": (run, None), "another pull request": (run, 13),
            "no called workflows": (ci_run(referenced_workflows=[]), 12),
            "called workflows missing": (ci_run(referenced_workflows=None), 12),
            "two commits": (ci_run(referenced_workflows=[dict(run["referenced_workflows"][0]),
                                                         dict(run["referenced_workflows"][1], sha=OTHER)]), 12),
            "a workflow pinned to main": (ci_run(referenced_workflows=[
                dict(run["referenced_workflows"][0]),
                dict(run["referenced_workflows"][1], ref="refs/heads/main", sha=OTHER)]), 12),
            "every workflow pinned to main": (ci_run(referenced_workflows=[
                dict(each, ref="refs/heads/main", sha=OTHER) for each in run["referenced_workflows"]]), 12),
            "not a commit": (ci_run(referenced_workflows=[dict(each, sha="main")
                                                          for each in run["referenced_workflows"]]), 12),
            "a workflow of another repository": (ci_run(referenced_workflows=[
                dict(run["referenced_workflows"][0]),
                dict(run["referenced_workflows"][1], path=f"other/repo/.github/workflows/windows.yml@{MERGE}")]), 12),
            "a path outside the workflows folder": (ci_run(referenced_workflows=[
                dict(each, path=f"{REPO}/elsewhere/apple.yml@{MERGE}") for each in run["referenced_workflows"]]), 12),
            "a path at another commit": (ci_run(referenced_workflows=[
                dict(each, path=f"{REPO}/.github/workflows/apple.yml@{OTHER}") for each in run["referenced_workflows"]]),
                12),
            "a path missing": (ci_run(referenced_workflows=[{"ref": "refs/pull/12/merge", "sha": MERGE}]), 12),
        }
        for case, (candidate, number) in cases.items():
            with self.subTest(case=case):
                self.assertIsNone(definition_commit(candidate, number, REPO))

    def test_other_events_have_none(self):
        for event in ["workflow_dispatch", "schedule", None]:
            with self.subTest(event=event):
                self.assertIsNone(definition_commit(ci_run(event=event), 12, REPO))


class TestedPullTest(unittest.TestCase):
    def test_the_one_open_pull_request_at_the_run_head_is_the_tested_one(self):
        self.assertEqual(12, tested_pull(ci_run(), [pull()], REPO))

    def test_a_pull_request_with_a_newer_head_is_stale(self):
        self.assertIsNone(tested_pull(ci_run(), [pull(sha=OTHER)], REPO))

    def test_anything_but_one_matching_open_pull_request_has_none(self):
        cases = {"none": [], "two": [pull(), pull(number=13)], "closed": [pull(state="closed")],
                 "another branch": [pull(head={"sha": HEAD, "ref": "other", "repo": {"full_name": REPO}})],
                 "from a fork": [pull(head={"sha": HEAD, "ref": "feature", "repo": {"full_name": "fork/repo"}})],
                 "into another repository": [pull(base={"repo": {"full_name": "other/repo"}})],
                 "boolean number": [pull(number=True)], "not an object": ["12"], "number 0": [pull(number=0)]}
        for case, pulls in cases.items():
            with self.subTest(case=case):
                self.assertIsNone(tested_pull(ci_run(), pulls, REPO))

    def test_an_open_pull_request_from_a_fork_is_the_tested_one(self):
        run = ci_run(head_repository={"full_name": "fork/repo", "owner": {"login": "fork"}})
        found = pull(head={"sha": HEAD, "ref": "feature", "repo": {"full_name": "fork/repo"}})
        self.assertEqual(12, tested_pull(run, [found], REPO))

    def test_missing_values_never_match_each_other(self):
        deleted = pull(head={"sha": HEAD, "ref": "feature", "repo": None})
        cases = {"deleted fork": (ci_run(head_repository={"full_name": None, "owner": {"login": "ghost"}}), deleted),
                 "no branch": (ci_run(head_branch=None), pull(head={"sha": HEAD, "ref": None, "repo": {"full_name": REPO}})),
                 "empty branch": (ci_run(head_branch=""), pull(head={"sha": HEAD, "ref": "", "repo": {"full_name": REPO}})),
                 "no head": (ci_run(head_sha=None), pull(head={"sha": None, "ref": "feature", "repo": {"full_name": REPO}})),
                 "head not a commit": (ci_run(head_sha="main"),
                                       pull(head={"sha": "main", "ref": "feature", "repo": {"full_name": REPO}})),
                 "no repository names": (ci_run(head_repository={"full_name": "", "owner": {"login": "o"}}),
                                         pull(head={"sha": HEAD, "ref": "feature", "repo": {"full_name": ""}})),
                 "no base name": (ci_run(), pull(base={"repo": {}}))}
        for case, (run, found) in cases.items():
            with self.subTest(case=case):
                self.assertIsNone(tested_pull(run, [found], REPO))


class PullIdentityTest(unittest.TestCase):
    def test_the_run_names_its_pull_request(self):
        self.assertEqual(12, pull_identity(ci_run(), REPO))
        self.assertEqual(12, pull_identity(ci_run(referenced_workflows=[]), REPO))
        self.assertEqual(12, pull_identity(ci_run(pull_requests=[]), REPO))

    def test_a_merge_ref_counts_only_from_a_workflow_of_this_repository(self):
        foreign = {"path": f"other/repo/.github/workflows/x.yml@{OTHER}", "ref": "refs/pull/13/merge", "sha": OTHER}
        elsewhere = {"path": f"{REPO}/tools/x.yml@{OTHER}", "ref": "refs/pull/13/merge", "sha": OTHER}
        self.assertIsNone(pull_identity(ci_run(pull_requests=[], referenced_workflows=[foreign]), REPO))
        self.assertIsNone(pull_identity(ci_run(pull_requests=[], referenced_workflows=[elsewhere]), REPO))
        run = ci_run(pull_requests=[])
        self.assertEqual(12, pull_identity(ci_run(pull_requests=[],
                                                  referenced_workflows=run["referenced_workflows"] + [foreign]), REPO))

    def test_a_run_that_names_no_pull_request_or_two_has_none(self):
        run = ci_run()
        cases = {"none": ci_run(pull_requests=[], referenced_workflows=[]),
                 "two in the run": ci_run(pull_requests=[{"number": 12}, {"number": 13}]),
                 "the run and its merge commit disagree": ci_run(pull_requests=[{"number": 13}]),
                 "two merge commits": ci_run(referenced_workflows=[
                     dict(run["referenced_workflows"][0]),
                     dict(run["referenced_workflows"][1], ref="refs/pull/13/merge")]),
                 "not numbers": ci_run(pull_requests=[{"number": True}, {"number": "12"}, {"number": 0}, "12"],
                                       referenced_workflows=[]),
                 "missing": ci_run(pull_requests=None, referenced_workflows=None)}
        for case, candidate in cases.items():
            with self.subTest(case=case):
                self.assertIsNone(pull_identity(candidate, REPO))


class StillCurrentTest(unittest.TestCase):
    def test_a_failed_first_attempt_is_current(self):
        self.assertTrue(still_current({"status": "completed", "conclusion": "failure", "run_attempt": 1}))

    def test_a_run_that_changed_only_its_status_is_not_current(self):
        for status in ["queued", "in_progress", "waiting", "requested", "pending", None]:
            with self.subTest(status=status):
                self.assertFalse(still_current({"status": status, "conclusion": "failure", "run_attempt": 1}))

    def test_a_run_someone_reran_is_not_current(self):
        for run in [{"status": "queued", "conclusion": None, "run_attempt": 2},
                    {"status": "in_progress", "conclusion": None, "run_attempt": 2},
                    {"status": "completed", "conclusion": "failure", "run_attempt": 2},
                    {"status": "completed", "conclusion": "success", "run_attempt": 2}]:
            with self.subTest(run=run):
                self.assertFalse(still_current(run))

    def test_a_first_attempt_that_did_not_fail_is_not_current(self):
        for conclusion in ["success", "cancelled", "timed_out", None]:
            with self.subTest(conclusion=conclusion):
                self.assertFalse(still_current({"status": "completed", "conclusion": conclusion, "run_attempt": 1}))

    def test_an_attempt_that_is_not_the_number_one_is_not_current(self):
        for attempt in [True, 1.0, "1", None]:
            with self.subTest(attempt=attempt):
                self.assertFalse(still_current({"status": "completed", "conclusion": "failure", "run_attempt": attempt}))

    def test_a_run_without_its_fields_is_not_current(self):
        self.assertFalse(still_current({}))


class RerunUnstartedMainTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.trusted = Path(folder.name) / "ci.yml"
        self.trusted.write_bytes(TRUSTED)

    def decide(self, github: FakeGitHub, *extra: str) -> tuple[int, str]:
        output = io.StringIO()
        arguments = ["--repo", REPO, "--run-id", "5", "--trusted-ci", str(self.trusted), *extra]
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            status = main(arguments, lambda repo: github)
        return status, output.getvalue()

    def ci_failure(self, run: dict | None = None, **options) -> FakeGitHub:
        apple = unstarted()
        jobs = [job("Select jobs", "success"), job("Build and test", "success"), apple, required()]
        run = run or ci_run()
        return FakeGitHub([run, copy.deepcopy(run)], jobs, took_by_no_runner(apple), **options)

    def test_a_pull_request_run_that_lost_a_job_to_no_runner_is_rerun(self):
        github = self.ci_failure()
        self.assertEqual((0, "rerun=true\n"), self.decide(github))
        self.assertEqual([5], github.reruns)
        self.assertEqual([("owner", "feature"), ("owner", "feature")], github.pull_reads)

    def test_the_live_push_run_whose_apple_workflow_was_abandoned_is_rerun(self):
        # The shape of CI run 53175910346 once Required checks reads "abandoned" as a needed job not passing: the
        # Apple workflow's job has no entry of its own, and its one inner job was never acquired.
        def ran(name: str, *steps: str) -> dict:
            return job(name, "success", steps=[step(each, "success") for each in ("Set up job", *steps, "Complete job")])

        apple = unstarted("Apple / iOS simulator build and test")
        aggregate = required(steps=[step("Set up job", "success"), step(READ, "success"), step(VERDICT, "failure"),
                                    step("Check out the scripts", "skipped"),
                                    step("Download the Linux JVM test results", "skipped"),
                                    step("Download the results of the first Windows shard", "skipped"),
                                    step("Download the results of the second Windows shard", "skipped"),
                                    step("Check the JVM test skips and the Windows shards", "skipped"),
                                    step("Complete job", "success")])
        jobs = [ran("Build and test", "Test and build"), ran("Select jobs", "Select the jobs this change needs"),
                ran("Windows / Windows package and launch", "Install the first MSI"), apple,
                ran("Windows / JVM tests (2 of 2)", "Run the shared JVM tests"),
                ran("Windows / JVM tests (1 of 2)", "Run the shared JVM tests"), aggregate]
        run = ci_run("push", head_sha="974c00f31d62730a68241841fba65bf594571565",
                     referenced_workflows=[{"path": f"{REPO}/.github/workflows/apple.yml@974c00f31d62730a68241841fba65bf594571565",
                                            "ref": "refs/heads/main", "sha": "974c00f31d62730a68241841fba65bf594571565"}])
        github = FakeGitHub([run, copy.deepcopy(run)], jobs, took_by_no_runner(apple),
                            files={"974c00f31d62730a68241841fba65bf594571565": TRUSTED})
        self.assertEqual((0, "rerun=true\n"), self.decide(github))
        self.assertEqual([5], github.reruns)
        aggregate["steps"][1] = step(READ, "failure")
        aggregate["steps"][2] = step(VERDICT, "skipped")
        github = FakeGitHub([run, copy.deepcopy(run)], jobs, took_by_no_runner(apple),
                            files={"974c00f31d62730a68241841fba65bf594571565": TRUSTED})
        self.assertEqual((0, "rerun=false\n"), self.decide(github))

    def test_a_push_run_that_lost_a_job_to_no_runner_is_rerun(self):
        github = self.ci_failure(ci_run("push"))
        self.assertEqual((0, "rerun=true\n"), self.decide(github))
        self.assertEqual([5], github.reruns)
        self.assertEqual([], github.pull_reads)

    def test_a_dry_run_reruns_nothing(self):
        github = self.ci_failure()
        self.assertEqual((0, "rerun=true\n"), self.decide(github, "--dry-run"))
        self.assertEqual([], github.reruns)

    def test_a_run_whose_ci_yml_is_not_the_default_branchs_keeps_required_checks(self):
        changed = TRUSTED.replace(b"Required checks\n", b"Required checks\n    steps: [{run: make check}]\n")
        for case, files in {"changed verdict body": {MERGE: changed}, "a byte more": {MERGE: TRUSTED + b"\n"},
                            "head changed, merge commit fetched": {HEAD: TRUSTED, MERGE: changed},
                            "unreadable": {}}.items():
            with self.subTest(case=case):
                github = self.ci_failure(files=files)
                self.assertEqual((0, "rerun=false\n"), self.decide(github))
                self.assertEqual([], github.reruns)

    def test_a_ci_yml_that_is_not_the_default_branchs_takes_away_only_the_exemption(self):
        apple, aggregate = unstarted(), unstarted(AGGREGATE)
        cases = {"Required checks no runner took": [job("Build and test", "success"), apple, aggregate],
                 "no Required checks": [job("Build and test", "success"), apple]}
        for case, jobs in cases.items():
            with self.subTest(case=case):
                github = FakeGitHub([ci_run(), ci_run()], jobs, took_by_no_runner(apple, aggregate),
                                    files={MERGE: TRUSTED + b"# changed\n"})
                self.assertEqual((0, "rerun=true\n"), self.decide(github))
                self.assertEqual([5], github.reruns)

    def test_a_pull_request_run_whose_merge_commit_is_unclear_keeps_required_checks(self):
        run = ci_run(referenced_workflows=[dict(each, ref="refs/heads/main", sha=HEAD)
                                           for each in ci_run()["referenced_workflows"]])
        github = self.ci_failure(run)
        self.assertEqual((0, "rerun=false\n"), self.decide(github))

    def test_two_required_checks_jobs_are_not_rerun(self):
        apple = unstarted()
        jobs = [job("Build and test", "success"), apple, required(), required()]
        github = FakeGitHub([ci_run()], jobs, took_by_no_runner(apple))
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_required_checks_failure_in_another_workflow_is_not_rerun(self):
        apple = unstarted("iOS simulator build and test")
        github = FakeGitHub([ci_run("workflow_dispatch", name="Apple", path=".github/workflows/apple.yml")],
                            [apple, required()], took_by_no_runner(apple))
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_another_workflow_that_lost_a_job_to_no_runner_is_rerun(self):
        apple = unstarted("iOS simulator build and test")
        github = FakeGitHub([ci_run("workflow_dispatch", name="Apple", path=".github/workflows/apple.yml")],
                            [apple], took_by_no_runner(apple))
        self.assertEqual((0, "rerun=true\n"), self.decide(github))
        self.assertEqual([5], github.reruns)

    def test_a_pull_request_run_whose_head_moved_on_is_not_rerun(self):
        for case, pulls in {"moved before the decision": [[pull(sha=OTHER)]],
                            "moved before the rerun": [[pull()], [pull(sha=OTHER)]],
                            "closed before the rerun": [[pull()], []]}.items():
            with self.subTest(case=case):
                github = self.ci_failure(pulls=pulls)
                self.assertEqual((0, "rerun=false\n"), self.decide(github))
                self.assertEqual([], github.reruns)

    def test_a_pull_request_replaced_from_the_same_branch_and_head_is_not_rerun(self):
        github = self.ci_failure(pulls=[[pull(12)], [pull(13)]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)
        apple = unstarted("iOS simulator build and test")
        run = ci_run(name="Apple", path=".github/workflows/apple.yml")
        github = FakeGitHub([run], [apple], took_by_no_runner(apple), pulls=[[pull(12)], [pull(13)]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_run_for_one_pull_request_is_not_rerun_for_another_at_the_same_head(self):
        apple, aggregate = unstarted(), unstarted(AGGREGATE)
        jobs = [job("Build and test", "success"), apple, aggregate]
        github = FakeGitHub([ci_run(), ci_run()], jobs, took_by_no_runner(apple, aggregate),
                            pulls=[[pull(13)], [pull(13)]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)
        other = unstarted("iOS simulator build and test")
        run = ci_run(name="Apple", path=".github/workflows/apple.yml", referenced_workflows=[])
        github = FakeGitHub([run], [other], took_by_no_runner(other), pulls=[[pull(13)]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_fork_run_named_only_by_a_foreign_workflow_is_not_rerun_for_a_local_pull_request(self):
        fork = {"full_name": "fork/repo", "owner": {"login": "fork"}}
        foreign = {"path": f"other/repo/.github/workflows/x.yml@{OTHER}", "ref": "refs/pull/13/merge", "sha": OTHER}
        apple = unstarted("iOS simulator build and test")
        run = ci_run(name="Apple", path=".github/workflows/apple.yml", pull_requests=[], head_repository=fork,
                     referenced_workflows=[foreign])
        local = pull(13, head={"sha": HEAD, "ref": "feature", "repo": {"full_name": "fork/repo"}})
        github = FakeGitHub([run, copy.deepcopy(run)], [apple], took_by_no_runner(apple), pulls=[[local]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_pull_request_run_that_names_no_pull_request_is_not_rerun(self):
        apple = unstarted("iOS simulator build and test")
        run = ci_run(name="Apple", path=".github/workflows/apple.yml", pull_requests=[], referenced_workflows=[])
        github = FakeGitHub([run], [apple], took_by_no_runner(apple))
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_fork_pull_request_run_named_by_its_merge_commit_is_rerun(self):
        fork = {"full_name": "fork/repo", "owner": {"login": "fork"}}
        run = ci_run(pull_requests=[], head_repository=fork)
        found = pull(head={"sha": HEAD, "ref": "feature", "repo": {"full_name": "fork/repo"}})
        github = self.ci_failure(run, pulls=[[found]])
        self.assertEqual((0, "rerun=true\n"), self.decide(github))
        self.assertEqual([("fork", "feature"), ("fork", "feature")], github.pull_reads)

    def test_a_run_still_in_progress_when_first_read_is_not_rerun(self):
        apple = unstarted()
        github = FakeGitHub([ci_run("push", status="in_progress", conclusion=None), ci_run("push")],
                            [job("Build and test", "success"), apple], took_by_no_runner(apple))
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_merge_queue_run_is_not_rerun_while_no_merge_queue_is_in_use(self):
        apple = unstarted()
        run = ci_run("merge_group", head_branch="gh-readonly-queue/main/pr-12-" + HEAD)
        github = FakeGitHub([run], [job("Build and test", "success"), apple], took_by_no_runner(apple))
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_pull_request_run_of_another_workflow_whose_head_moved_on_is_not_rerun(self):
        apple = unstarted("iOS simulator build and test")
        run = ci_run(name="Apple", path=".github/workflows/apple.yml")
        github = FakeGitHub([run], [apple], took_by_no_runner(apple), pulls=[[pull(sha=OTHER)]])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.reruns)

    def test_a_run_that_is_no_longer_its_failed_first_attempt_is_not_rerun(self):
        apple = unstarted()
        for current in [ci_run("push", run_attempt=2), ci_run("push", status="in_progress"),
                        ci_run("push", run_attempt=True)]:
            with self.subTest(current=current):
                github = FakeGitHub([ci_run("push"), current], [job("Build and test", "success"), apple],
                                    took_by_no_runner(apple))
                self.assertEqual((0, "rerun=false\n"), self.decide(github))
                self.assertEqual([], github.reruns)

    def test_a_run_with_no_job_no_runner_took_reads_nothing_more(self):
        github = FakeGitHub([ci_run()], [job("Build and test", "failure"), required()], pulls=[])
        self.assertEqual((0, "rerun=false\n"), self.decide(github))
        self.assertEqual([], github.pull_reads)

    def test_unreadable_answers_fail_without_a_decision(self):
        for case, jobs in {"no jobs": [], "not jobs": [[]]}.items():
            with self.subTest(case=case):
                github = FakeGitHub([ci_run()], jobs)
                self.assertEqual((1, ""), self.decide(github))
                self.assertEqual([], github.reruns)
        github = FakeGitHub([[]], [unstarted()])
        self.assertEqual((1, ""), self.decide(github))

    def test_an_answer_gh_could_not_give_fails_without_a_decision(self):
        class Failing(FakeGitHub):
            def jobs(self, run_id: int) -> list:
                raise GitHubError("gh api failed")

        self.assertEqual((1, ""), self.decide(Failing([ci_run()], [])))

    def test_a_job_list_cut_off_in_a_line_is_unreadable(self):
        from rerun_unstarted import json_lines
        with self.assertRaises(UnreadableInput):
            json_lines([json.dumps(unstarted()), json.dumps(job("Build and test", "failure"))[:20]], "The job list")

    def test_missing_arguments_fail_without_a_decision(self):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as exit:
                main(["--repo", REPO], lambda repo: FakeGitHub([ci_run()], []))
        self.assertEqual((2, ""), (exit.exception.code, output.getvalue()))


class WorkflowCommandTest(unittest.TestCase):
    """Job names come from the workflow a pull request may change, and the runner acts on `::` commands."""

    NAMES = ["##[error]x", "prefix ##[add-mask]secret", "##[stop-commands]token", "x ##[stop-commands]tok",
             "::error::x", "::add-mask::secret", "  ::warning::indented", "x\n::set-output name=a::b",
             "x\r::stop-commands::token"]

    def output(self, github: FakeGitHub) -> tuple[int, str, str]:
        with tempfile.TemporaryDirectory() as folder:
            trusted = Path(folder) / "ci.yml"
            trusted.write_bytes(TRUSTED)
            stdout, stderr = io.StringIO(), io.StringIO()
            with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
                status = main(["--repo", REPO, "--run-id", "5", "--trusted-ci", str(trusted)], lambda repo: github)
        return status, stdout.getvalue(), stderr.getvalue()

    def assert_no_commands(self, text: str) -> None:
        self.assertNotIn("##[", text)
        for line in text.replace("\r", "\n").splitlines():
            self.assertFalse(line.lstrip().startswith("::"), repr(line))

    def test_job_names_never_print_as_workflow_commands(self):
        for name in self.NAMES:
            with self.subTest(name=name):
                started, untaken = job(name, "failure"), unstarted(name)
                github = FakeGitHub([ci_run()], [started, untaken, required()], took_by_no_runner(untaken))
                status, stdout, stderr = self.output(github)
                self.assertEqual((0, "rerun=false\n"), (status, stdout))
                self.assert_no_commands(stderr)
                self.assertTrue("%3A%3A" in stderr or "%23%23" in stderr, stderr)

    def test_an_error_prints_as_one_workflow_command(self):
        class Failing(FakeGitHub):
            def jobs(self, run_id: int) -> list:
                raise GitHubError("gh api failed: HTTP 502\n::add-mask::secret\r\n::error::x")

        status, stdout, stderr = self.output(Failing([ci_run()], []))
        self.assertEqual((1, ""), (status, stdout))
        lines = stderr.replace("\r", "\n").splitlines()
        self.assertEqual(["::error::gh api failed: HTTP 502%0A::add-mask::secret%0D%0A::error::x"], lines)


FAKE_GH = """#!{python}
import base64, json, os, sys
arguments = " ".join(sys.argv[1:])
with open(os.environ["FAKE_GH_LOG"], "a") as log:
    log.write(arguments + "\\n")
for pattern, status, stdout, stderr in json.load(open(os.environ["FAKE_GH_RULES"])):
    if pattern in arguments:
        sys.stdout.buffer.write(base64.b64decode(stdout["base64"]) if isinstance(stdout, dict) else stdout.encode())
        sys.stderr.write(stderr)
        sys.exit(status)
sys.stderr.write("fake gh: no rule for " + arguments + "\\n")
sys.exit(1)
"""


class GitHubAdapterTest(unittest.TestCase):
    """Runs the adapter against a `gh` on PATH that answers from a list of rules."""

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        gh = self.folder / "gh"
        gh.write_text(FAKE_GH.format(python=sys.executable))
        gh.chmod(0o755)
        self.log = self.folder / "log"
        self.log.write_text("")
        self.rules_file = self.folder / "rules.json"
        self.trusted = self.folder / "ci.yml"
        self.trusted.write_bytes(TRUSTED)
        environment = mock.patch.dict(os.environ, {"PATH": f"{self.folder}{os.pathsep}{os.environ['PATH']}",
                                                   "FAKE_GH_LOG": str(self.log),
                                                   "FAKE_GH_RULES": str(self.rules_file)})
        environment.start()
        self.addCleanup(environment.stop)

    def rules(self, *rules: tuple) -> None:
        self.rules_file.write_text(json.dumps([list(rule) for rule in rules]))

    def ci_failure_rules(self, *first: tuple) -> None:
        apple = unstarted()
        jobs = [job("Build and test", "success"), apple, required()]
        lines = "".join(json.dumps(each) + "\n" for each in jobs)
        self.rules(*first,
                   (f"actions/runs/5/attempts/1/jobs", 0, lines, ""),
                   ("actions/runs/5", 0, json.dumps(ci_run()), ""),
                   (f"check-runs/{apple['id']}/annotations", 0, json.dumps(NOT_ACQUIRED) + "\n", ""),
                   ("pulls?state=open", 0, json.dumps(pull()) + "\n", ""),
                   (f"contents/{CI_PATH}?ref={MERGE}", 0, TRUSTED.decode(), ""),
                   ("run rerun 5", 0, "", ""))

    def main(self, *extra: str) -> tuple[int, str, str]:
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            status = main(["--repo", REPO, "--run-id", "5", "--trusted-ci", str(self.trusted), *extra])
        return status, stdout.getvalue(), stderr.getvalue()

    def reruns(self) -> list[str]:
        return [line for line in self.log.read_text().splitlines() if line.startswith("run rerun")]

    def test_a_run_that_lost_a_job_to_no_runner_is_rerun_through_gh(self):
        self.ci_failure_rules()
        self.assertEqual((0, "rerun=true\n"), self.main()[:2])
        self.assertEqual([f"run rerun 5 --repo {REPO} --failed"], self.reruns())

    def test_every_read_that_gh_fails_raises(self):
        self.rules(("api", 1, "", "gh: Resource not accessible by integration (HTTP 403)\n"))
        github = GitHub(REPO)
        reads = {"run": lambda: github.run(5), "jobs": lambda: github.jobs(5),
                 "annotations": lambda: github.annotations(7), "open pulls": lambda: github.open_pulls("o", "b"),
                 "file": lambda: github.file(CI_PATH, MERGE)}
        for case, read in reads.items():
            with self.subTest(case=case):
                with self.assertRaises(GitHubError) as raised:
                    read()
                self.assertIn("HTTP 403", str(raised.exception))

    def test_a_ci_yml_that_gh_cannot_read_fails_without_a_decision_or_a_rerun(self):
        for case, stderr in {"forbidden": "gh: Resource not accessible by integration (HTTP 403)\n",
                             "rate limited": "gh: API rate limit exceeded (HTTP 429)\n",
                             "outage": "gh: Bad gateway (HTTP 502)\n",
                             "missing": "gh: No commit found for the ref (HTTP 404)\n"}.items():
            with self.subTest(case=case):
                self.log.write_text("")
                self.ci_failure_rules((f"contents/{CI_PATH}", 1, "", stderr))
                status, stdout, errors = self.main()
                self.assertEqual((1, ""), (status, stdout))
                self.assertIn(f"::error::gh api -H Accept: application/vnd.github.raw repos/{REPO}/contents/{CI_PATH}",
                              errors)
                self.assertIn(stderr.strip().split("(")[-1], errors)
                self.assertEqual([], self.reruns())

    def test_a_line_holding_a_character_splitlines_would_split_on_is_one_job(self):
        apple = unstarted("Apple\u0085 / iOS\u2028simulator")
        jobs = [job("Build and test", "success"), apple]
        raw = "".join(json.dumps(each, ensure_ascii=False) + "\n" for each in jobs).encode()
        self.assertIn(b"\xc2\x85", raw)
        self.rules(("actions/runs/5/attempts/1/jobs", 0, {"base64": base64.b64encode(raw).decode()}, ""),
                   ("actions/runs/5", 0, json.dumps(ci_run("push")), ""),
                   (f"check-runs/{apple['id']}/annotations", 0, json.dumps(NOT_ACQUIRED) + "\n", ""),
                   ("run rerun 5", 0, "", ""))
        self.assertEqual((0, "rerun=true\n"), self.main()[:2])

    def test_answers_that_are_not_utf_8_fail_without_a_decision(self):
        invalid = {"base64": base64.b64encode(b'{"id": 1, "name": "\xff"}\n').decode()}
        for case, rules in {"jobs": [("actions/runs/5/attempts/1/jobs", 0, invalid, ""),
                                     ("actions/runs/5", 0, json.dumps(ci_run("push")), "")],
                            "run": [("actions/runs/5", 0, invalid, "")]}.items():
            with self.subTest(case=case):
                self.rules(*rules)
                status, stdout, errors = self.main()
                self.assertEqual((1, ""), (status, stdout))
                self.assertIn("::error::", errors)
                self.assertEqual([], self.reruns())

    def test_the_branch_is_encoded_in_the_pull_request_lookup(self):
        self.rules(("pulls?state=open", 0, "", ""))
        self.assertEqual([], GitHub(REPO).open_pulls("owner", "feat/a&b=c?d#e"))
        self.assertEqual([f"api repos/{REPO}/pulls?state=open&head=owner%3Afeat%2Fa%26b%3Dc%3Fd%23e&per_page=100 "
                          "--paginate --jq .[]"], self.log.read_text().splitlines())

    def test_a_rerun_that_gh_refuses_fails_with_a_message(self):
        self.ci_failure_rules(("run rerun 5", 1, "", "gh: run 5 cannot be rerun (HTTP 403)\n"))
        status, stdout, errors = self.main()
        self.assertEqual((1, "rerun=true\n"), (status, stdout))
        self.assertIn("::error::gh run rerun 5", errors)
        self.assertIn("cannot be rerun", errors)


class RequiredChecksWorkflowTest(unittest.TestCase):
    def test_the_verdict_step_follows_the_read_and_fails_only_by_exiting(self):
        text = CI.read_text()
        read = f"      - name: {AGGREGATE_READ}\n        id: needs\n"
        verdict = (f"      - name: {AGGREGATE_VERDICT}\n        if: steps.needs.outputs.passed != 'true'\n"
                   "        run: exit 1\n\n")
        self.assertIn(f"    name: {AGGREGATE}\n", text)
        self.assertIn("name: CI\n", text.splitlines(keepends=True)[0])
        self.assertEqual(1, text.count(read))
        self.assertEqual(1, text.count(verdict))
        self.assertEqual(1, text.count(f"- name: {AGGREGATE_VERDICT}\n"))
        between = text[text.index(read) + len(read):text.index(verdict)]
        self.assertNotIn("- name:", between)
        self.assertIn('echo "passed=$passed" >> "$GITHUB_OUTPUT"\n', between)


def read_step_script() -> str:
    lines = CI.read_text().splitlines()
    start = lines.index(f"      - name: {AGGREGATE_READ}")
    run = next(number for number in range(start, len(lines)) if lines[number] == "        run: |")
    body = []
    for line in lines[run + 1:]:
        if line and not line.startswith("          "):
            break
        body.append(line[10:])
    return "\n".join(body).rstrip() + "\n"


def needs(changes: str = "success", build: str = "success", windows: str = "success", apple: str = "success",
          selection=None) -> str:
    selection = {"windows": "true", "apple": "true"} if selection is None else selection
    return json.dumps({"changes": {"result": changes, "outputs": selection}, "build": {"result": build, "outputs": {}},
                       "windows": {"result": windows, "outputs": {}}, "apple": {"result": apple, "outputs": {}}})


class RequiredChecksReadStepTest(unittest.TestCase):
    """Runs the read step of Required checks as GitHub runs a bash step."""

    def read(self, value: str) -> tuple[int, str]:
        with tempfile.TemporaryDirectory() as folder:
            script, output = Path(folder) / "read.sh", Path(folder) / "output"
            script.write_text(read_step_script())
            output.write_text("")
            environment = dict(os.environ, NEEDS=value, GITHUB_OUTPUT=str(output))
            result = subprocess.run(["bash", "--noprofile", "--norc", "-eo", "pipefail", str(script)],
                                    env=environment, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            self.log = result.stdout.decode()
            return result.returncode, output.read_text()

    def test_every_needed_job_passed_or_was_not_needed(self):
        self.assertEqual((0, "passed=true\n"), self.read(needs()))
        self.assertEqual((0, "passed=true\n"), self.read(needs(windows="skipped", apple="skipped",
                                                               selection={"windows": "false", "apple": "false"})))

    def test_a_needed_job_that_did_not_pass_is_read_as_not_passed(self):
        cases = {"apple failed": needs(apple="failure"), "apple cancelled": needs(apple="cancelled"),
                 "apple needed but skipped": needs(apple="skipped"),
                 "apple not needed but ran": needs(selection={"windows": "true", "apple": "false"}),
                 "build failed": needs(build="failure"),
                 "select jobs failed": needs(changes="failure", build="skipped", windows="skipped", apple="skipped",
                                             selection={}),
                 "select jobs cancelled": needs(changes="cancelled", windows="skipped", apple="skipped", selection={})}
        for case, value in cases.items():
            with self.subTest(case=case):
                self.assertEqual((0, "passed=false\n"), self.read(value))

    def test_a_needed_job_abandoned_is_read_as_not_passed(self):
        # GitHub gave needs.apple.result == "abandoned" when the Apple workflow's one job was never acquired.
        live = ('{ "changes": {"result":"success","outputs":{"windows":"true","apple":"true"}}, '
                '"build": {"result":"success"}, "windows": {"result":"success"}, '
                '"apple": {"result":"abandoned","outputs":{}} }')
        self.assertEqual((0, "passed=false\n"), self.read(live))
        self.assertIn("::error::apple is abandoned, not success", self.log)
        cases = {"windows abandoned": needs(windows="abandoned"),
                 "build abandoned": needs(build="abandoned"),
                 "select jobs abandoned": needs(changes="abandoned", windows="skipped", apple="skipped", selection={}),
                 "abandoned after select jobs failed": needs(changes="failure", windows="skipped", apple="abandoned",
                                                             selection={}),
                 "abandoned although not selected": needs(apple="abandoned",
                                                          selection={"windows": "true", "apple": "false"})}
        for case, value in cases.items():
            with self.subTest(case=case):
                self.assertEqual((0, "passed=false\n"), self.read(value))

    def test_an_unknown_result_fails_the_read_and_names_the_job_and_value(self):
        status, output = self.read(needs(apple="superseded"))
        self.assertNotEqual(0, status)
        self.assertEqual("", output)
        self.assertIn('apple has the result "superseded"', self.log)
        self.assertNotIn("(not a string)", self.log)
        status, output = self.read(needs(selection={"windows": "true", "apple": "maybe"}))
        self.assertNotEqual(0, status)
        self.assertIn('Select jobs gave apple "maybe"', self.log)

    def test_a_result_or_selection_that_is_not_exactly_a_known_value_fails_the_read(self):
        cases = {"selection false and a newline": needs(selection={"windows": "true", "apple": "false\n"}),
                 "selection true and a newline": needs(selection={"windows": "true\n", "apple": "true"}),
                 "selection with a space": needs(selection={"windows": " true", "apple": "true"}),
                 "selection boolean": needs(selection={"windows": True, "apple": True}),
                 "selection missing": needs(selection={"windows": "true"}),
                 "selection other": needs(selection={"windows": "true", "apple": "yes"}),
                 "result and a newline": needs(build="success\n"),
                 "result of a dependent and a newline": needs(changes="failure", windows="skipped\n",
                                                              apple="skipped", selection={}),
                 "result unknown": needs(apple="neutral"),
                 "job missing": json.dumps({"changes": {"result": "success", "outputs": {"windows": "true",
                                                                                        "apple": "true"}}}),
                 "not an object": "[]", "not JSON": "not json"}
        for case, value in cases.items():
            with self.subTest(case=case):
                status, output = self.read(value)
                self.assertNotEqual(0, status)
                self.assertEqual("", output)


if __name__ == "__main__":
    unittest.main()
