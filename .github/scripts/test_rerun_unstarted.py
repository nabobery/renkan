from __future__ import annotations

import contextlib
import io
import json
import unittest

from rerun_unstarted import main, rerun, still_current

CHECK = "Check that every needed job passed"


def step(name: str, conclusion: str) -> dict:
    return {"name": name, "status": "completed", "conclusion": conclusion}


def job(name: str, conclusion: str, started: bool = True) -> dict:
    if started:
        return {"name": name, "conclusion": conclusion, "steps": [step("Set up job", "success")], "runner_id": 7}
    return {"name": name, "conclusion": conclusion, "steps": [], "runner_id": 0}


def required(conclusion: str = "failure", steps: list | None = None) -> dict:
    if steps is None:
        steps = [step("Set up job", "success"), step(CHECK, "failure"), step("Check out the scripts", "skipped"),
                 step("Check the JVM test skips and the Windows shards", "skipped"), step("Complete job", "success")]
    return {"name": "Required checks", "conclusion": conclusion, "steps": steps, "runner_id": 9}


class RerunUnstartedTest(unittest.TestCase):
    def test_a_started_failure_beside_an_unstarted_required_checks_is_not_rerun(self):
        jobs = [job("build", "success"), job("windows / JVM tests (1 of 2)", "failure"),
                job("Required checks", "cancelled", started=False)]
        self.assertFalse(rerun(jobs))

    def test_an_ordinary_test_failure_is_not_rerun(self):
        jobs = [job("build", "failure"), required()]
        self.assertFalse(rerun(jobs))

    def test_a_job_no_runner_picked_up_is_rerun(self):
        jobs = [job("build", "success"), job("apple / iOS", "cancelled", started=False), required()]
        self.assertTrue(rerun(jobs))

    def test_an_unstarted_required_checks_alone_is_rerun(self):
        jobs = [job("build", "success"), job("Required checks", "cancelled", started=False)]
        self.assertTrue(rerun(jobs))

    def test_required_checks_that_went_wrong_itself_is_not_rerun(self):
        cases = {
            "set up failed": required(steps=[step("Set up job", "failure"), step(CHECK, "skipped"),
                                             step("Complete job", "success")]),
            "shard check failed": required(steps=[step("Set up job", "success"), step(CHECK, "success"),
                                                  step("Check the JVM test skips and the Windows shards", "failure"),
                                                  step("Complete job", "success")]),
            "two steps failed": required(steps=[step("Set up job", "success"), step(CHECK, "failure"),
                                                step("Complete job", "failure")]),
            "timed out": required(conclusion="timed_out", steps=[step("Set up job", "success"),
                                                                 step(CHECK, "cancelled")]),
            "cancelled": required(conclusion="cancelled", steps=[step("Set up job", "success"),
                                                                 step(CHECK, "cancelled")]),
            "check cancelled": required(steps=[step("Set up job", "success"), step(CHECK, "cancelled")]),
        }
        for case, aggregate in cases.items():
            with self.subTest(case=case):
                jobs = [job("build", "success"), job("apple / iOS", "cancelled", started=False), aggregate]
                self.assertFalse(rerun(jobs))

    def test_required_checks_whose_steps_cannot_be_read_is_not_rerun(self):
        for steps in [None, [], "steps", ["Set up job"], [step("Set up job", "success"), {"name": CHECK}]]:
            with self.subTest(steps=steps):
                aggregate = required()
                aggregate["steps"] = steps
                jobs = [job("build", "success"), job("apple / iOS", "cancelled", started=False), aggregate]
                self.assertFalse(rerun(jobs))

    def test_an_unstarted_job_beside_a_started_failure_is_not_rerun(self):
        jobs = [job("build", "failure"), job("apple / iOS", "cancelled", started=False), required()]
        self.assertFalse(rerun(jobs))

    def test_a_job_cancelled_after_it_started_is_not_rerun(self):
        jobs = [job("apple / iOS", "cancelled"), required()]
        self.assertFalse(rerun(jobs))

    def test_a_job_whose_steps_are_missing_is_not_taken_as_unstarted(self):
        for steps in [None, "missing"]:
            with self.subTest(steps=steps):
                unknown = {"name": "apple / iOS", "conclusion": "cancelled", "runner_id": 0}
                if steps is None:
                    unknown["steps"] = None
                self.assertFalse(rerun([unknown, required()]))

    def test_a_run_whose_jobs_all_passed_is_not_rerun(self):
        jobs = [job("build", "success"), job("windows / desktop", "skipped"), job("Required checks", "success")]
        self.assertFalse(rerun(jobs))


class StillCurrentTest(unittest.TestCase):
    def test_a_failed_first_attempt_is_current(self):
        self.assertTrue(still_current({"status": "completed", "conclusion": "failure", "run_attempt": 1}))

    def test_a_run_someone_reran_is_not_current(self):
        for run in [{"status": "queued", "conclusion": None, "run_attempt": 2},
                    {"status": "in_progress", "conclusion": None, "run_attempt": 2},
                    {"status": "completed", "conclusion": "failure", "run_attempt": 2},
                    {"status": "completed", "conclusion": "success", "run_attempt": 2}]:
            with self.subTest(run=run):
                self.assertFalse(still_current(run))

    def test_a_first_attempt_that_did_not_fail_is_not_current(self):
        for conclusion in ["success", "cancelled", None]:
            with self.subTest(conclusion=conclusion):
                self.assertFalse(still_current({"status": "completed", "conclusion": conclusion, "run_attempt": 1}))

    def test_a_run_without_its_fields_is_not_current(self):
        self.assertFalse(still_current({}))


class RerunUnstartedInputTest(unittest.TestCase):
    def decide(self, text: str, *arguments: str) -> tuple[int, str]:
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(io.StringIO()):
            status = main(list(arguments), io.StringIO(text))
        return status, output.getvalue()

    def test_a_whole_job_list_prints_the_decision(self):
        lines = "".join(json.dumps(each) + "\n" for each in [job("apple / iOS", "cancelled", started=False)])
        self.assertEqual((0, "rerun=true\n"), self.decide(lines))

    def test_an_empty_job_list_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide(""))

    def test_a_job_list_cut_off_in_a_line_fails_without_a_decision(self):
        whole = json.dumps(job("apple / iOS", "cancelled", started=False))
        cut = json.dumps(job("build", "failure"))[:20]
        self.assertEqual((1, ""), self.decide(f"{whole}\n{cut}"))

    def test_the_run_prints_whether_it_is_still_current(self):
        run = {"status": "completed", "conclusion": "failure", "run_attempt": 1}
        self.assertEqual((0, "current=true\n"), self.decide(json.dumps(run), "--run"))
        run["run_attempt"] = 2
        self.assertEqual((0, "current=false\n"), self.decide(json.dumps(run), "--run"))

    def test_a_run_that_is_not_whole_fails_without_a_decision(self):
        self.assertEqual((1, ""), self.decide('{"status": "comp', "--run"))
        self.assertEqual((1, ""), self.decide("[]", "--run"))

    def test_unknown_arguments_fail_without_a_decision(self):
        self.assertEqual((2, ""), self.decide("", "--runs"))


if __name__ == "__main__":
    unittest.main()
