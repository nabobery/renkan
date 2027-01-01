from __future__ import annotations

import contextlib
import io
import json
import tempfile
import unittest
from pathlib import Path

from rerun_unstarted import AGGREGATE, AGGREGATE_READ, AGGREGATE_VERDICT, main, rerun, still_current

CI = Path(__file__).resolve().parent.parent / "workflows" / "ci.yml"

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


def step(name: str, conclusion: str, status: str = "completed") -> dict:
    return {"name": name, "status": status, "conclusion": conclusion}


def job(name: str, conclusion: str, steps: list[dict] | None = None) -> dict:
    number = next(ids)
    return {"id": number, "name": name, "status": "completed", "conclusion": conclusion,
            "check_run_url": f"https://api.github.com/repos/owner/repo/check-runs/{number}",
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
    return job("Required checks", conclusion, steps=steps)


def took_by_no_runner(*jobs: dict) -> dict[int, list]:
    return {each["id"]: [NOT_ACQUIRED, QUEUE_NOTICE] for each in jobs}


class NotAcquiredTest(unittest.TestCase):
    def test_a_job_no_runner_took_is_rerun(self):
        apple = unstarted()
        self.assertTrue(rerun([job("Build and test", "success"), apple], took_by_no_runner(apple)))

    def test_a_started_macos_job_that_failed_is_not_rerun(self):
        apple = job("Apple / iOS simulator build and test", "failure",
                    steps=[step("Set up job", "success"), step("Run the shared tests on Kotlin/Native", "failure"),
                           step("Complete job", "success")])
        apple["labels"] = ["macos-26"]
        self.assertFalse(rerun([job("Build and test", "success"), apple, required()], took_by_no_runner(apple)))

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
        self.assertFalse(rerun([job("Build and test", "failure"), apple, required()], took_by_no_runner(apple)))

    def test_a_queued_job_cancelled_because_its_matrix_stopped_is_not_rerun(self):
        arm = unstarted("macOS DMG (arm64)")
        intel = job("macOS DMG (x86_64)", "failure",
                    steps=[step("Set up job", "success"), step("Check the signature and Gatekeeper's verdict", "failure")])
        self.assertFalse(rerun([arm, intel], {arm["id"]: [MATRIX_STOPPED, QUEUE_NOTICE]}))

    def test_a_run_whose_jobs_all_passed_is_not_rerun(self):
        jobs = [job("Build and test", "success"), job("Windows / JVM tests (1 of 2)", "skipped"),
                job("Required checks", "success")]
        self.assertFalse(rerun(jobs, {}))


class RequiredChecksTest(unittest.TestCase):
    def decide(self, aggregate: dict) -> bool:
        apple = unstarted()
        return rerun([job("Select jobs", "success"), job("Build and test", "success"), apple, aggregate],
                     took_by_no_runner(apple))

    def test_required_checks_failing_because_a_needed_job_did_not_pass_is_rerun(self):
        self.assertTrue(self.decide(required()))

    def test_required_checks_no_runner_took_is_rerun(self):
        aggregate = unstarted("Required checks")
        self.assertTrue(rerun([job("Build and test", "success"), aggregate], took_by_no_runner(aggregate)))

    def test_required_checks_whose_read_of_the_results_failed_is_not_rerun(self):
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
                self.assertFalse(self.decide(required(steps=steps)))

    def test_required_checks_that_went_wrong_in_another_way_is_not_rerun(self):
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
        }
        for case, aggregate in cases.items():
            with self.subTest(case=case):
                self.assertFalse(self.decide(aggregate))

    def test_required_checks_whose_steps_cannot_be_read_is_not_rerun(self):
        for steps in [None, [], "steps", [READ, VERDICT], [step(READ, "success"), {"name": VERDICT}],
                      [step(READ, "success"), {"name": VERDICT, "conclusion": "failure"}]]:
            with self.subTest(steps=steps):
                aggregate = required()
                aggregate["steps"] = steps
                self.assertFalse(self.decide(aggregate))
        aggregate = required()
        del aggregate["steps"]
        self.assertFalse(self.decide(aggregate))


class RequiredChecksWorkflowTest(unittest.TestCase):
    def test_the_verdict_step_follows_the_read_and_fails_only_by_exiting(self):
        text = CI.read_text()
        read = f"      - name: {AGGREGATE_READ}\n        id: needs\n"
        verdict = (f"      - name: {AGGREGATE_VERDICT}\n        if: steps.needs.outputs.passed != 'true'\n"
                   "        run: exit 1\n\n")
        self.assertIn(f"    name: {AGGREGATE}\n", text)
        self.assertEqual(1, text.count(read))
        self.assertEqual(1, text.count(verdict))
        self.assertEqual(1, text.count(f"- name: {AGGREGATE_VERDICT}\n"))
        between = text[text.index(read) + len(read):text.index(verdict)]
        self.assertNotIn("- name:", between)
        self.assertIn('echo "passed=$passed" >> "$GITHUB_OUTPUT"\n', between)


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


class RerunUnstartedInputTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)

    def decide(self, text: str, *arguments: str) -> tuple[int, str]:
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            try:
                status = main(list(arguments), io.StringIO(text))
            except SystemExit as exit:
                status = exit.code
        return status, output.getvalue()

    def lines(self, *jobs: dict) -> str:
        return "".join(json.dumps(each) + "\n" for each in jobs)

    def save(self, job_id: int, text: str) -> None:
        (self.folder / f"{job_id}.jsonl").write_text(text)

    def test_the_candidates_are_the_jobs_shaped_like_ones_no_runner_took(self):
        apple, build = unstarted(), job("Build and test", "failure")
        self.assertEqual((0, f"{apple['id']}\n"), self.decide(self.lines(build, apple), "--candidates"))

    def test_a_job_whose_saved_annotations_say_no_runner_took_it_is_rerun(self):
        apple = unstarted()
        self.save(apple["id"], self.lines(NOT_ACQUIRED, QUEUE_NOTICE))
        self.assertEqual((0, "rerun=true\n"), self.decide(self.lines(apple), "--annotations", str(self.folder)))

    def test_a_job_without_saved_annotations_is_not_rerun(self):
        self.assertEqual((0, "rerun=false\n"), self.decide(self.lines(unstarted()), "--annotations", str(self.folder)))

    def test_annotations_that_are_not_whole_fail_without_a_decision(self):
        apple = unstarted()
        self.save(apple["id"], json.dumps(NOT_ACQUIRED)[:30])
        self.assertEqual((1, ""), self.decide(self.lines(apple), "--annotations", str(self.folder)))

    def test_an_empty_job_list_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide("", "--annotations", str(self.folder)))
        self.assertEqual((1, ""), self.decide("", "--candidates"))

    def test_a_job_list_cut_off_in_a_line_fails_without_a_decision(self):
        whole = json.dumps(unstarted())
        cut = json.dumps(job("Build and test", "failure"))[:20]
        self.assertEqual((1, ""), self.decide(f"{whole}\n{cut}", "--annotations", str(self.folder)))
        self.assertEqual((1, ""), self.decide(f"{whole}\n{cut}", "--candidates"))

    def test_a_job_list_holding_something_other_than_jobs_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide("[]\n", "--annotations", str(self.folder)))

    def test_the_run_prints_whether_it_is_still_current(self):
        run = {"status": "completed", "conclusion": "failure", "run_attempt": 1}
        self.assertEqual((0, "current=true\n"), self.decide(json.dumps(run), "--run"))
        run["run_attempt"] = True
        self.assertEqual((0, "current=false\n"), self.decide(json.dumps(run), "--run"))

    def test_a_run_that_is_not_whole_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide('{"status": "comp', "--run"))
        self.assertEqual((1, ""), self.decide("[]", "--run"))

    def test_no_mode_or_two_modes_fail_without_a_decision(self):
        self.assertEqual((2, ""), self.decide(""))
        self.assertEqual((2, ""), self.decide("", "--run", "--candidates"))


if __name__ == "__main__":
    unittest.main()
